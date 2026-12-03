/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.Context;
import android.hardware.biometrics.common.CommonProps;
import android.hardware.biometrics.common.ComponentInfo;
import android.hardware.biometrics.common.SensorStrength;
import android.hardware.biometrics.face.FaceSensorType;
import android.hardware.biometrics.face.IFace;
import android.hardware.biometrics.face.ISession;
import android.hardware.biometrics.face.ISessionCallback;
import android.hardware.biometrics.face.SensorProps;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;
import android.util.Log;

import vendor.oplus.hardware.biometrics.face.V1_0.IBiometricsFace;
import vendor.oplus.hardware.biometrics.face.V1_0.SwitchType;

/** android.hardware.biometrics.face.IFace for the Find X structured light module. */
final class FaceHal extends IFace.Stub {
    private static final String TAG = "Face3d/FaceHal";

    private static final int SENSOR_ID = 1;
    private static final int MAX_ENROLLMENTS_PER_USER = 1;
    /** Templates of the oplus HAL, one directory per user. */
    private static final String DATA_DIR = "/data/vendor/face/";

    private final Handler mHandler;
    private final OplusDaemon mDaemon;
    private final IrCamera mCamera;
    private final PreviewCamera mPreview;
    private final Slider mSlider;
    private final LaserGuard mGuard;
    private final EnrollmentStore mStore;

    FaceHal(Context context) {
        HandlerThread thread = new HandlerThread("Face3d");
        thread.start();
        mHandler = new Handler(thread.getLooper());
        mDaemon = new OplusDaemon(mHandler);
        mCamera = new IrCamera(context);
        mPreview = new PreviewCamera(context);
        mSlider = new Slider(context);
        mGuard = new LaserGuard(context);
        mStore = new EnrollmentStore(context);
    }

    @Override
    public SensorProps[] getSensorProps() {
        ComponentInfo info = new ComponentInfo();
        info.componentId = "faceSensor";
        info.hardwareVersion = "mx6300";
        info.firmwareVersion = "";
        info.serialNumber = "";
        info.softwareVersion = "oplus-face@1.0";

        SensorProps props = new SensorProps();
        props.commonProps = new CommonProps();
        props.commonProps.sensorId = SENSOR_ID;
        props.commonProps.sensorStrength = SensorStrength.STRONG;
        props.commonProps.maxEnrollmentsPerUser = MAX_ENROLLMENTS_PER_USER;
        props.commonProps.componentInfo = new ComponentInfo[] { info };
        props.sensorType = FaceSensorType.IR;
        props.halControlsPreview = true;
        props.supportsDetectInteraction = false;
        return new SensorProps[] { props };
    }

    @Override
    public ISession createSession(int sensorId, int userId, ISessionCallback cb) {
        Log.i(TAG, "createSession sensor " + sensorId + " user " + userId);
        Session session = new Session(userId, cb, mHandler, mDaemon, mCamera, mPreview, mSlider,
                mGuard,
                mStore);
        mHandler.post(() -> {
            mDaemon.setListener(session);
            IBiometricsFace hal = mDaemon.get();
            if (hal == null) {
                return;
            }
            try {
                int result = hal.setActiveUser(userId, DATA_DIR + userId);
                Log.i(TAG, "setActiveUser " + userId + " = " + result);
                restoreAttention(hal, userId);
            } catch (RemoteException e) {
                Log.e(TAG, "setActiveUser failed", e);
            }
        });
        return session;
    }

    /** The HAL forgets the closed eyes setting when it restarts. */
    private void restoreAttention(IBiometricsFace hal, int userId) throws RemoteException {
        int[] ids = mStore.get(userId);
        if (ids.length == 0) {
            return;
        }
        boolean enabled = mStore.getAttention(userId);
        int result = hal.updateSettingSwitchStatus(SwitchType.TYPE_CLOSE_EYE_DETECT, enabled);
        Log.i(TAG, "Restored closed eyes check " + enabled + " = " + result);
    }

    @Override
    public String getInterfaceHash() {
        return IFace.HASH;
    }

    @Override
    public int getInterfaceVersion() {
        return IFace.VERSION;
    }
}
