/*
 * Copyright (C) 2019 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.camerahelper;

import android.annotation.NonNull;
import android.app.Service;
import android.content.Intent;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

public class CameraMotorService extends Service implements Handler.Callback {
    private static final boolean DEBUG = true;
    private static final String TAG = "CameraMotorService";

    public static final int CAMERA_EVENT_DELAY_TIME = 100; // ms

    public static final int MSG_CAMERA_CLOSED = 1000;
    public static final int MSG_CAMERA_OPEN = 1001;

    public static final String ACTION_HOLD_DOWN = "org.lineageos.camerahelper.HOLD_DOWN";
    public static final String ACTION_FACE_UNLOCK = "org.lineageos.camerahelper.FACE_UNLOCK";
    public static final String EXTRA_ACTIVE = "active";
    private static final String FACE_UNLOCK_CAMERA = "face_unlock";

    private static volatile boolean sFallProtection;
    private static Handler sHandler;
    private static CameraMotorMover sMover;

    private final Handler mHandler = new Handler(this);
    private final CameraMotorMover mMover = new CameraMotorMover(mHandler);

    private final Set<String> mOpenCameras = new HashSet<>();
    private final Set<String> mTorchCameras = new HashSet<>();

    private final CameraManager.AvailabilityCallback mAvailabilityCallback =
            new CameraManager.AvailabilityCallback() {
                @Override
                public void onCameraAvailable(@NonNull String cameraId) {
                    super.onCameraAvailable(cameraId);

                    mOpenCameras.remove(cameraId);
                    updateCameraState();
                }

                @Override
                public void onCameraUnavailable(@NonNull String cameraId) {
                    super.onCameraUnavailable(cameraId);

                    mOpenCameras.add(cameraId);
                    updateCameraState();
                }
            };

    private final CameraManager.TorchCallback mTorchCallback =
            new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(@NonNull String cameraId, boolean enabled) {
                    if (enabled) {
                        mTorchCameras.add(cameraId);
                    } else {
                        mTorchCameras.remove(cameraId);
                    }
                    updateCameraState();
                }

                @Override
                public void onTorchModeUnavailable(@NonNull String cameraId) {
                    mTorchCameras.remove(cameraId);
                    updateCameraState();
                }
            };

    @Override
    public void onCreate() {
        sHandler = mHandler;
        sMover = mMover;
        CameraManager cameraManager = getSystemService(CameraManager.class);
        cameraManager.registerAvailabilityCallback(mAvailabilityCallback, mHandler);
        cameraManager.registerTorchCallback(mTorchCallback, mHandler);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (DEBUG) Log.d(TAG, "Starting service");
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_HOLD_DOWN.equals(action)) {
                setFallProtection(true);
            } else if (ACTION_FACE_UNLOCK.equals(action)) {
                if (intent.getBooleanExtra(EXTRA_ACTIVE, false)) {
                    mOpenCameras.add(FACE_UNLOCK_CAMERA);
                } else {
                    mOpenCameras.remove(FACE_UNLOCK_CAMERA);
                }
                updateCameraState();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (DEBUG) Log.d(TAG, "Destroying service");
        sHandler = null;
        sMover = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static void setFallProtection(boolean active) {
        sFallProtection = active;
        if (sHandler != null) {
            sHandler.removeMessages(MSG_CAMERA_OPEN);
            sHandler.removeMessages(MSG_CAMERA_CLOSED);
        }
        if (sMover != null) {
            sMover.cancel();
        }
    }

    private void updateCameraState() {
        boolean inUse = !mOpenCameras.isEmpty() || !mTorchCameras.isEmpty();
        if (sFallProtection && !inUse) {
            sFallProtection = false;
        }
        mHandler.removeMessages(MSG_CAMERA_OPEN);
        mHandler.removeMessages(MSG_CAMERA_CLOSED);
        mHandler.sendEmptyMessageDelayed(!sFallProtection && inUse
                ? MSG_CAMERA_OPEN : MSG_CAMERA_CLOSED, CAMERA_EVENT_DELAY_TIME);
    }

    @Override
    public boolean handleMessage(Message msg) {
        if (!sFallProtection) {
            mMover.move(msg.what == MSG_CAMERA_OPEN);
        }
        return true;
    }
}
