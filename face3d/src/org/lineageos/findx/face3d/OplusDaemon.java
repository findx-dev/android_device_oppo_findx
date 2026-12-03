/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.os.Handler;
import android.os.IHwBinder;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import vendor.oplus.hardware.biometrics.face.V1_0.IBiometricsFace;
import vendor.oplus.hardware.biometrics.face.V1_0.IBiometricsFaceClientCallback;

/**
 * Connection to vendor.oplus.hardware.biometrics.face@1.0. Callbacks arrive on
 * hwbinder threads and are forwarded to the listener on the service handler.
 */
final class OplusDaemon extends IBiometricsFaceClientCallback.Stub
        implements IHwBinder.DeathRecipient {
    private static final String TAG = "Face3d/Daemon";

    /** Extra tasks reported through onExtralTaskAcquired(). */
    static final int TASK_DEPTH_TOO_NEAR = 303;
    static final int TASK_CALIBRATION = 304;
    static final int TASK_DOE_PRECHECK_RESULT = 306;
    static final int TASK_DOE_CHECK_RESULT = 307;
    static final int TASK_START_DOE_CHECK = 308;

    /** onAcquired() codes asking to switch the RDI stream. */
    static final int ACQUIRED_SWITCH_TO_IR = 301;
    static final int ACQUIRED_SWITCH_TO_DEPTH = 302;

    interface Listener {
        void onEnrollResult(int faceId, int userId, int remaining);
        void onAuthenticated(int faceId, int userId, int retryTimes, List<Byte> token);
        void onAcquired(int userId, int acquiredInfo, int vendorCode);
        void onError(int userId, int error, int vendorCode);
        void onRemoved(int[] faceIds, int userId);
        void onEnumerate(int[] faceIds, int userId);
        void onLockoutChanged(long duration);
        void onExtraTask(int type, int info);
        void onDaemonDied();
    }

    private final Handler mHandler;
    private IBiometricsFace mHal;
    private Listener mListener;

    OplusDaemon(Handler handler) {
        mHandler = handler;
    }

    void setListener(Listener listener) {
        mListener = listener;
    }

    /** Returns the HAL, connecting and registering the callback if needed. */
    synchronized IBiometricsFace get() {
        if (mHal != null) {
            return mHal;
        }
        try {
            IBiometricsFace hal = IBiometricsFace.getService(true);
            if (hal == null) {
                Log.e(TAG, "oplus face HAL is not available");
                return null;
            }
            hal.linkToDeath(this, 0);
            long deviceId = hal.setCallback(this);
            Log.i(TAG, "Connected to oplus face HAL, deviceId " + deviceId);
            mHal = hal;
        } catch (RemoteException | RuntimeException e) {
            Log.e(TAG, "Failed to connect to oplus face HAL", e);
        }
        return mHal;
    }

    @Override
    public void serviceDied(long cookie) {
        Log.e(TAG, "oplus face HAL died");
        synchronized (this) {
            mHal = null;
        }
        mHandler.post(() -> {
            if (mListener != null) mListener.onDaemonDied();
        });
    }

    private static int[] toArray(ArrayList<Integer> list) {
        int[] out = new int[list != null ? list.size() : 0];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    @Override
    public void onEnrollResult(long deviceId, int faceId, int userId, int remaining) {
        Log.d(TAG, "onEnrollResult faceId " + faceId + " remaining " + remaining);
        mHandler.post(() -> {
            if (mListener != null) mListener.onEnrollResult(faceId, userId, remaining);
        });
    }

    @Override
    public void onAuthenticated(long deviceId, int faceId, int userId, int retryTimes,
            ArrayList<Byte> token) {
        StringBuilder hex = new StringBuilder();
        if (token != null) {
            for (byte b : token) hex.append(String.format("%02x", b));
        }
        Log.d(TAG, "onAuthenticated faceId " + faceId + " retry " + retryTimes
                + " token " + hex);
        mHandler.post(() -> {
            if (mListener != null) mListener.onAuthenticated(faceId, userId, retryTimes, token);
        });
    }

    @Override
    public void onAcquired(long deviceId, int userId, int acquiredInfo, int vendorCode) {
        Log.d(TAG, "onAcquired " + acquiredInfo + " vendor " + vendorCode);
        mHandler.post(() -> {
            if (mListener != null) mListener.onAcquired(userId, acquiredInfo, vendorCode);
        });
    }

    @Override
    public void onError(long deviceId, int userId, int error, int vendorCode) {
        Log.d(TAG, "onError " + error + " vendor " + vendorCode);
        mHandler.post(() -> {
            if (mListener != null) mListener.onError(userId, error, vendorCode);
        });
    }

    @Override
    public void onRemoved(long deviceId, ArrayList<Integer> faceIds, int userId) {
        Log.d(TAG, "onRemoved " + faceIds);
        int[] ids = toArray(faceIds);
        mHandler.post(() -> {
            if (mListener != null) mListener.onRemoved(ids, userId);
        });
    }

    @Override
    public void onEnumerate(long deviceId, ArrayList<Integer> faceIds, int userId) {
        Log.d(TAG, "onEnumerate " + faceIds);
        int[] ids = toArray(faceIds);
        mHandler.post(() -> {
            if (mListener != null) mListener.onEnumerate(ids, userId);
        });
    }

    @Override
    public void onLockoutChanged(long duration) {
        Log.d(TAG, "onLockoutChanged " + duration);
        mHandler.post(() -> {
            if (mListener != null) mListener.onLockoutChanged(duration);
        });
    }

    @Override
    public void onExtralTaskAcquired(long deviceId, int type, int info) {
        Log.d(TAG, "onExtralTaskAcquired " + type + " info " + info);
        mHandler.post(() -> {
            if (mListener != null) mListener.onExtraTask(type, info);
        });
    }

    @Override
    public void onFailReasonAcquired(long deviceId, int acquiredInfo) {
        Log.d(TAG, "onFailReasonAcquired " + acquiredInfo);
    }

    /** Stock forwards filter hints at most this often. */
    private static final long FILTER_HINT_INTERVAL_MS = 500;
    private long mLastFilterHint;
    private int mLastFilterCode = -1;

    @Override
    public void onFilterFailedAcquired(long deviceId, int acquiredInfo) {
        Log.d(TAG, "onFilterFailedAcquired " + acquiredInfo);
        // Pose and detection hints (too left, not detected, ...) for the UI.
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (this) {
            if (acquiredInfo == mLastFilterCode && now - mLastFilterHint < FILTER_HINT_INTERVAL_MS) {
                return;
            }
            mLastFilterCode = acquiredInfo;
            mLastFilterHint = now;
        }
        mHandler.post(() -> {
            if (mListener != null) mListener.onAcquired(0, acquiredInfo, 0);
        });
    }

    @Override
    public void onStaticsReport(int sexuality, int age) {}

    @Override
    public void unlockRawImageDelivery(int clientMode) {
        Log.d(TAG, "unlockRawImageDelivery " + clientMode);
    }
}
