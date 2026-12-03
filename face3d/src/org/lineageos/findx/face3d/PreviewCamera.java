/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Front RGB camera preview shown by Settings during enrollment. Every camera
 * on this HAL costs the whole camera budget, so the preview has to be opened
 * by the same process as the IR camera: camera service lets one process go
 * over the budget, but evicts a second process. Stock did the same from
 * system_server.
 *
 * Failures are only logged, enrollment does not depend on the preview.
 *
 * start() and stop() block until the camera is streaming or closed, so the
 * preview never opens or closes while the IR camera does; overlapping
 * teardown left the camera request manager in a bad state and the next secure
 * IR session hung the device.
 */
final class PreviewCamera {
    private static final String TAG = "Face3d/Preview";

    private static final String CAMERA_ID = "1";
    private static final long TIMEOUT_MS = 3000;

    private final Context mContext;
    private final Handler mHandler;

    private CameraDevice mDevice;
    private CameraCaptureSession mSession;
    private Surface mSurface;
    /** Bumped on every start/stop so late callbacks of an old preview are dropped. */
    private int mGeneration;
    /** Released once the current start attempt streams or fails. */
    private CountDownLatch mStarted;

    PreviewCamera(Context context) {
        mContext = context;
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    /** Starts streaming into the surface and waits until it streams or fails. */
    void start(Surface surface) {
        if (surface == null || !surface.isValid()) {
            Log.d(TAG, "No preview surface");
            return;
        }
        CountDownLatch started = new CountDownLatch(1);
        mHandler.post(() -> {
            closeCamera();
            int generation = ++mGeneration;
            mSurface = surface;
            mStarted = started;
            try {
                mContext.getSystemService(CameraManager.class).openCamera(CAMERA_ID,
                        new CameraDevice.StateCallback() {
                            @Override
                            public void onOpened(CameraDevice camera) {
                                if (generation != mGeneration) {
                                    camera.close();
                                    started.countDown();
                                    return;
                                }
                                mDevice = camera;
                                createSession(generation);
                            }

                            @Override
                            public void onDisconnected(CameraDevice camera) {
                                Log.w(TAG, "Preview camera disconnected");
                                camera.close();
                                if (camera == mDevice) mDevice = null;
                                started.countDown();
                            }

                            @Override
                            public void onError(CameraDevice camera, int error) {
                                Log.e(TAG, "Preview camera error " + error);
                                camera.close();
                                if (camera == mDevice) mDevice = null;
                                started.countDown();
                            }
                        }, mHandler);
            } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
                Log.e(TAG, "Failed to open preview camera", e);
                started.countDown();
            }
        });
        await(started, "start");
    }

    private void createSession(int generation) {
        try {
            mDevice.createCaptureSession(Collections.singletonList(mSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (generation != mGeneration || mDevice == null) {
                                session.close();
                                mStarted.countDown();
                                return;
                            }
                            mSession = session;
                            try {
                                CaptureRequest.Builder builder = mDevice.createCaptureRequest(
                                        CameraDevice.TEMPLATE_PREVIEW);
                                builder.addTarget(mSurface);
                                builder.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                session.setRepeatingRequest(builder.build(), null, mHandler);
                                Log.i(TAG, "Preview started");
                            } catch (CameraAccessException | IllegalStateException e) {
                                Log.e(TAG, "Failed to start preview", e);
                            }
                            mStarted.countDown();
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            Log.e(TAG, "Preview session configuration failed");
                            mStarted.countDown();
                        }
                    }, mHandler);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            Log.e(TAG, "Failed to create preview session", e);
            mStarted.countDown();
        }
    }

    /** Stops the preview and waits until the camera is closed. */
    void stop() {
        CountDownLatch closed = new CountDownLatch(1);
        mHandler.post(() -> {
            mGeneration++;
            closeCamera();
            closed.countDown();
        });
        await(closed, "stop");
    }

    private static void await(CountDownLatch latch, String what) {
        try {
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "Preview " + what + " timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeCamera() {
        if (mSession != null) {
            mSession.close();
            mSession = null;
        }
        if (mDevice != null) {
            mDevice.close();
            mDevice = null;
            Log.i(TAG, "Preview stopped");
        }
        mSurface = null;
    }
}
