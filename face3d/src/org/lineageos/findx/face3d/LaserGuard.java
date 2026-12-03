/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

/**
 * Eye safety for the laser dot projector, following the stock
 * StructureLightProtect:
 *  - the laser is switched off while the HAL reports the face closer than
 *    DISTANCE_THRESHOLD, and only resumed once the structured light proximity
 *    sensor reports the face moved away;
 *  - the drive current follows the ambient light (1 A in bright light, 500 mA
 *    otherwise);
 *  - temperature compensation is triggered periodically while active;
 *  - after repeated DOE check failures the laser is disabled for good.
 */
final class LaserGuard {
    private static final String TAG = "Face3d/LaserGuard";

    private static final int DISTANCE_THRESHOLD = 2000;
    private static final int MIN_OPEN_CLOSE_TIME_MS = 300;
    private static final int TEMPERATURE_INTERVAL_MS = 1500;
    private static final int BRIGHT_LUX = 8000;
    private static final int DARK_LUX = 5000;
    private static final int DOE_MAX_BROKEN_TIMES = 3;

    /** OPPO sensor hub structured light proximity sensor. */
    private static final int TYPE_STRUCTURE_PROXIMITY = 33171007;
    private static final String PROP_STRUCTURE_THRESHOLD = "sys.oppo.structure.distance";
    private static final int DEFAULT_STRUCTURE_THRESHOLD = 120;

    private static final String PREFS = "laser_guard";
    private static final String KEY_DOE_BROKEN = "doe_broken";

    private final Object mLock = new Object();
    private final Handler mHandler;
    private final SensorManager mSensorManager;
    private final SharedPreferences mPrefs;

    private boolean mActive;
    private boolean mLaserClosed;
    private boolean mDoeBroken;
    private boolean mDoeTempBroken;
    private int mDoeBrokenCount;
    private boolean mBright = true;
    private long mLastResumeTime;
    private boolean mStructureListening;
    private boolean mLightListening;
    private int mStructureThreshold = DEFAULT_STRUCTURE_THRESHOLD;
    /** Whether the depth (laser) stream is on; the driver rejects current changes otherwise. */
    private boolean mLaserRunning;

    private final Runnable mTemperatureCompensation = new Runnable() {
        @Override
        public void run() {
            Nodes.write(Nodes.TEMPERATURE_COMPENSATION, "1");
            mHandler.postDelayed(this, TEMPERATURE_INTERVAL_MS);
        }
    };

    private final SensorEventListener mListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event.sensor.getType() == TYPE_STRUCTURE_PROXIMITY) {
                onStructureProximity((int) event.values[0]);
            } else if (event.sensor.getType() == Sensor.TYPE_LIGHT) {
                onLight((int) event.values[0]);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    LaserGuard(Context context) {
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
        mSensorManager = context.getSystemService(SensorManager.class);
        mPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mDoeBroken = mPrefs.getBoolean(KEY_DOE_BROKEN, false);
        if (mDoeBroken) {
            Log.w(TAG, "DOE was marked broken earlier, laser stays disabled");
        }
    }

    boolean isDoeBroken() {
        synchronized (mLock) {
            return mDoeBroken;
        }
    }

    /** Called when an operation starts using the projector. */
    void start() {
        synchronized (mLock) {
            mActive = true;
            mLaserClosed = false;
            mDoeTempBroken = false;
            mBright = true;
            if (mDoeBroken) {
                closeLaserLocked();
            }
        }
        mHandler.post(mTemperatureCompensation);
        registerLight();
    }

    /** Called when the operation stopped and the projector is off. */
    void stop() {
        synchronized (mLock) {
            mActive = false;
            mLaserRunning = false;
        }
        mHandler.removeCallbacks(mTemperatureCompensation);
        unregisterStructure();
        unregisterLight();
    }

    /** Called by the camera when the laser (depth mode) is switched on or off. */
    void setLaserRunning(boolean running) {
        synchronized (mLock) {
            mLaserRunning = running;
            if (running && mActive && !mLaserClosed && !mBright) {
                Nodes.write(Nodes.LASER_POWER, Nodes.LASER_POWER_500MA);
            }
        }
    }

    /** Distance the HAL measured on a depth frame (TASK_DEPTH_TOO_NEAR). */
    void onDepthDistance(int distance) {
        synchronized (mLock) {
            if (!mActive || distance < 0) {
                return;
            }
            if (mDoeBroken || mDoeTempBroken) {
                closeLaserLocked();
                return;
            }
            if (mLaserClosed || distance >= DISTANCE_THRESHOLD) {
                return;
            }
            if (SystemClock.uptimeMillis() - mLastResumeTime < MIN_OPEN_CLOSE_TIME_MS) {
                Log.d(TAG, "Laser resumed too recently, ignoring distance " + distance);
                return;
            }
            Log.i(TAG, "Face too close (" + distance + "), switching the laser off");
            closeLaserLocked();
        }
        registerStructure();
    }

    /** Result of a DOE check (TASK_DOE_CHECK_RESULT). */
    void onDoeCheckResult(boolean ok) {
        synchronized (mLock) {
            if (ok) {
                if (mDoeBrokenCount < DOE_MAX_BROKEN_TIMES) {
                    mDoeBrokenCount = 0;
                }
                return;
            }
            mDoeBrokenCount++;
            if (mDoeBrokenCount >= DOE_MAX_BROKEN_TIMES) {
                Log.e(TAG, "DOE check failed " + mDoeBrokenCount + " times, disabling the laser");
                mDoeBroken = true;
                mPrefs.edit().putBoolean(KEY_DOE_BROKEN, true).apply();
                closeLaserLocked();
                Nodes.write(Nodes.DOE_SECURITY, "0");
            } else {
                Log.w(TAG, "DOE check failed, laser off for this session");
                mDoeTempBroken = true;
                closeLaserLocked();
            }
        }
    }

    private void closeLaserLocked() {
        mLaserClosed = true;
        Nodes.write(Nodes.LASER_POWER, Nodes.LASER_POWER_OFF);
    }

    private void onStructureProximity(int raw) {
        synchronized (mLock) {
            if (!mActive || raw > mStructureThreshold) {
                return;
            }
            if (mDoeBroken || mDoeTempBroken) {
                Log.i(TAG, "DOE may be broken, not resuming the laser");
            } else {
                Log.i(TAG, "Face moved away, resuming the laser");
                mLaserClosed = false;
                Nodes.write(Nodes.LASER_POWER,
                        mBright ? Nodes.LASER_POWER_1A : Nodes.LASER_POWER_500MA);
                mLastResumeTime = SystemClock.uptimeMillis();
            }
        }
        unregisterStructure();
    }

    private void onLight(int lux) {
        synchronized (mLock) {
            boolean bright;
            if (lux >= BRIGHT_LUX) {
                bright = true;
            } else if (lux <= DARK_LUX) {
                bright = false;
            } else {
                return;
            }
            if (bright == mBright) {
                return;
            }
            mBright = bright;
            // Only touch the drive current while the laser is actually running.
            if (mActive && !mLaserClosed && mLaserRunning) {
                Nodes.write(Nodes.LASER_POWER,
                        bright ? Nodes.LASER_POWER_1A : Nodes.LASER_POWER_500MA);
            }
        }
    }

    private void registerStructure() {
        synchronized (mLock) {
            if (mStructureListening) {
                return;
            }
            Sensor sensor = mSensorManager.getDefaultSensor(TYPE_STRUCTURE_PROXIMITY);
            if (sensor == null) {
                Log.e(TAG, "No structured light proximity sensor, laser stays off");
                return;
            }
            int threshold = SystemProperties.getInt(PROP_STRUCTURE_THRESHOLD, 0);
            mStructureThreshold = threshold != 0 ? threshold : DEFAULT_STRUCTURE_THRESHOLD;
            mSensorManager.registerListener(mListener, sensor,
                    SensorManager.SENSOR_DELAY_UI, mHandler);
            mStructureListening = true;
        }
    }

    private void unregisterStructure() {
        synchronized (mLock) {
            if (!mStructureListening) {
                return;
            }
            Sensor sensor = mSensorManager.getDefaultSensor(TYPE_STRUCTURE_PROXIMITY);
            mSensorManager.unregisterListener(mListener, sensor);
            mStructureListening = false;
        }
    }

    private void registerLight() {
        synchronized (mLock) {
            if (mLightListening) {
                return;
            }
            Sensor sensor = mSensorManager.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (sensor == null) {
                return;
            }
            mSensorManager.registerListener(mListener, sensor,
                    SensorManager.SENSOR_DELAY_UI, mHandler);
            mLightListening = true;
        }
    }

    private void unregisterLight() {
        synchronized (mLock) {
            if (!mLightListening) {
                return;
            }
            mSensorManager.unregisterListener(mListener,
                    mSensorManager.getDefaultSensor(Sensor.TYPE_LIGHT));
            mLightListening = false;
        }
    }
}
