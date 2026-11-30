/*
 * Copyright (C) 2019 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.camerahelper;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.util.Log;

final class TorchController {
    private static final String TAG = "TorchController";
    // Only the main rear camera has a flash.
    private static final String CAMERA_ID = "0";

    private final CameraManager mCameraManager;

    private volatile boolean mEnabled;

    TorchController(Context context, Handler handler) {
        mCameraManager = context.getSystemService(CameraManager.class);
        mCameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
            @Override
            public void onTorchModeChanged(String cameraId, boolean enabled) {
                if (CAMERA_ID.equals(cameraId)) {
                    mEnabled = enabled;
                }
            }

            @Override
            public void onTorchModeUnavailable(String cameraId) {
                if (CAMERA_ID.equals(cameraId)) {
                    mEnabled = false;
                }
            }
        }, handler);
    }

    boolean isEnabled() {
        return mEnabled;
    }

    void setEnabled(boolean enabled) {
        try {
            mCameraManager.setTorchMode(CAMERA_ID, enabled);
        } catch (CameraAccessException | IllegalArgumentException e) {
            Log.e(TAG, "Failed to turn " + (enabled ? "on" : "off") + " torch", e);
        }
    }
}
