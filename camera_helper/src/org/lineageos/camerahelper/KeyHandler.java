/*
 * Copyright (C) 2019 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.camerahelper;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager.NameNotFoundException;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.WindowManager;

import com.android.internal.os.DeviceKeyHandler;

public class KeyHandler implements DeviceKeyHandler {
    private static final String TAG = KeyHandler.class.getSimpleName();

    // Camera motor event key codes
    private static final int MOTOR_EVENT_MANUAL_TO_DOWN = 184;
    private static final int MOTOR_EVENT_UP = 185;
    private static final int MOTOR_EVENT_UP_ABNORMAL = 186;
    private static final int MOTOR_EVENT_UP_NORMAL = 187;
    private static final int MOTOR_EVENT_DOWN = 188;
    private static final int MOTOR_EVENT_DOWN_ABNORMAL = 189;
    private static final int MOTOR_EVENT_DOWN_NORMAL = 190;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final CameraMotorMover mMover = new CameraMotorMover(mHandler);
    private final TorchController mTorch;

    private int mUpAbnormalCount;
    private int mDownAbnormalCount;
    private volatile boolean mTorchOnRetract;

    public KeyHandler(Context context) {
        mContext = context;
        mTorch = new TorchController(context, mHandler);
    }

    public KeyEvent handleKeyEvent(KeyEvent event) {
        int scanCode = event.getScanCode();

        switch (scanCode) {
            case MOTOR_EVENT_MANUAL_TO_DOWN:
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    mUpAbnormalCount = 0;
                    mDownAbnormalCount = 0;
                    mTorchOnRetract = false;
                    sendAction(CameraMotorService.ACTION_HOLD_DOWN);
                    mTorch.setEnabled(false);
                    mMover.move(false);
                    showCameraMotorPressWarning();
                }
                break;
            case MOTOR_EVENT_UP_ABNORMAL:
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    mUpAbnormalCount++;
                    if (mUpAbnormalCount > CameraMotorController.MOTOR_MAX_RETRIES) {
                        mUpAbnormalCount = 0;
                        showCameraMotorCannotGoUpWarning();
                    }
                }
                break;
            case MOTOR_EVENT_DOWN_ABNORMAL:
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    mDownAbnormalCount++;
                    if (mDownAbnormalCount > CameraMotorController.MOTOR_MAX_RETRIES) {
                        mDownAbnormalCount = 0;
                        showCameraMotorCannotGoDownWarning();
                    }
                }
                break;
            case MOTOR_EVENT_UP_NORMAL:
                mUpAbnormalCount = 0;
                mDownAbnormalCount = 0;
                return event;
            case MOTOR_EVENT_DOWN:
                mUpAbnormalCount = 0;
                mTorchOnRetract = false;
                return event;
            case MOTOR_EVENT_DOWN_NORMAL:
                mUpAbnormalCount = 0;
                mDownAbnormalCount = 0;
                mTorchOnRetract = mTorch.isEnabled();
                if (mTorchOnRetract) {
                    // Turn off torch
                    mTorch.setEnabled(false);
                }
                return event;
            default:
                return event;
        }

        return null;
    }

    private void sendAction(String action) {
        Intent intent = new Intent(mContext, CameraMotorService.class);
        intent.setAction(action);
        try {
            mContext.startService(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to send motor action", e);
        }
    }

    private void startHome() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_HOME);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mContext.startActivity(intent);
    }

    private Context getPackageContext() {
        try {
            return mContext.createPackageContext("org.lineageos.camerahelper", 0);
        } catch (NameNotFoundException | SecurityException e) {
            Log.e(TAG, "Failed to create package context", e);
        }
        return null;
    }

    private void showCameraMotorCannotGoDownWarning() {
        // Show the alert
        mHandler.post(() -> {
            Context packageContext = getPackageContext();
            if (packageContext != null) {
                AlertDialog alertDialog = new AlertDialog.Builder(packageContext)
                        .setTitle(R.string.warning)
                        .setMessage(R.string.motor_cannot_go_down_message)
                        .setPositiveButton(R.string.retry, (dialog, which) -> {
                            // Close the camera
                            mTorchOnRetract = false;
                            mMover.move(false);
                        })
                        .create();
                alertDialog.getWindow().setType(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT);
                alertDialog.setCanceledOnTouchOutside(false);
                alertDialog.show();
            }
        });
    }

    private void showCameraMotorCannotGoUpWarning() {
        // Show the alert
        mHandler.post(() -> {
            Context packageContext = getPackageContext();
            if (packageContext != null) {
                AlertDialog alertDialog = new AlertDialog.Builder(packageContext)
                        .setTitle(R.string.warning)
                        .setMessage(R.string.motor_cannot_go_up_message)
                        .setNegativeButton(R.string.retry, (dialog, which) -> {
                            // Reopen the camera
                            if (mTorchOnRetract) {
                                mTorchOnRetract = false;
                                // Turn on torch
                                mTorch.setEnabled(true);
                            }
                            mMover.move(true);
                        })
                        .setPositiveButton(R.string.close, (dialog, which) -> {
                            // Close the camera
                            mTorchOnRetract = false;
                            mMover.move(false);
                            startHome();
                        })
                        .create();
                alertDialog.getWindow().setType(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT);
                alertDialog.setCanceledOnTouchOutside(false);
                alertDialog.show();
            }
        });
    }

    private void showCameraMotorPressWarning() {
        // Go back to home to close all camera apps first
        startHome();

        // Show the alert
        mHandler.post(() -> {
            Context packageContext = getPackageContext();
            if (packageContext != null) {
                AlertDialog alertDialog = new AlertDialog.Builder(packageContext)
                        .setTitle(R.string.warning)
                        .setMessage(R.string.motor_press_message)
                        .setPositiveButton(android.R.string.ok, null)
                        .create();
                alertDialog.getWindow().setType(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT);
                alertDialog.setCanceledOnTouchOutside(false);
                alertDialog.show();
            }
        });
    }
}
