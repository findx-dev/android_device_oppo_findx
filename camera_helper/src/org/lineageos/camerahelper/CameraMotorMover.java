/*
 * Copyright (C) 2019 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.camerahelper;

import android.os.Handler;
import android.util.Log;

final class CameraMotorMover implements Runnable {
    private static final String TAG = "CameraMotorMover";
    private static final boolean DEBUG = true;

    private static final int CHECK_DELAY = 1000; // ms

    private final Handler mHandler;

    private boolean mUp;
    private int mRetries;

    CameraMotorMover(Handler handler) {
        mHandler = handler;
    }

    void move(boolean up) {
        mHandler.post(() -> {
            mUp = up;
            mRetries = 0;
            mHandler.removeCallbacks(this);
            step();
        });
    }

    void cancel() {
        mHandler.removeCallbacks(this);
    }

    private void step() {
        if (DEBUG) {
            Log.d(TAG, (mUp ? "Raising" : "Lowering") + " camera"
                    + (mRetries > 0 ? " (retry)" : ""));
        }
        CameraMotorController.setMotorDirection(mUp
                ? CameraMotorController.DIRECTION_UP
                : CameraMotorController.DIRECTION_DOWN);
        CameraMotorController.setMotorEnabled();
        mHandler.postDelayed(this, CHECK_DELAY);
    }

    @Override
    public void run() {
        String position = mUp
                ? CameraMotorController.POSITION_UP
                : CameraMotorController.POSITION_DOWN;
        if (position.equals(CameraMotorController.getMotorPosition())) {
            mRetries = 0;
            return;
        }
        if (mRetries < CameraMotorController.MOTOR_MAX_RETRIES) {
            mRetries++;
            step();
        } else {
            Log.e(TAG, "Camera failed to " + (mUp ? "rise" : "lower"));
        }
    }
}
