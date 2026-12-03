/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemProperties;
import android.util.Log;
import android.view.Surface;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The IR camera (camera 3, Orbbec MX6300) streaming into a protected buffer
 * owned by seccamservice. seccamservice forwards every frame to the TA and the
 * TA result to the oplus face HAL by itself.
 *
 * All methods block and must be called from a worker thread.
 */
final class IrCamera {
    private static final String TAG = "Face3d/IrCamera";

    static final int RDI_IR = 1;
    static final int RDI_DEPTH = 2;

    private static final String CAMERA_ID = "3";
    private static final String TA_NAME = "seccamfacereg64";
    private static final int TA_BUFFER_SIZE = 665600;
    private static final int FRAME_CALLBACK_SIZE = 614400;
    private static final long TIMEOUT_MS = 5000;

    /**
     * The OPPO CHI override only builds the secure IR pipeline when the
     * camera client is the face unlock service, which it learns from here.
     */
    private static final String PROP_PACKAGE = "oppo.camera.packname";
    private static final String FACE_UNLOCK_PACKAGE = "android";

    interface Callback {
        void onCameraError();
    }

    private final Context mContext;
    private final Handler mCameraHandler;

    private SecCamClient mSecCam;
    private CameraDevice mDevice;
    private CameraCaptureSession mSession;
    private Surface mSurface;
    private Callback mCallback;
    private int mRdiMode;

    IrCamera(Context context) {
        mContext = context;
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mCameraHandler = new Handler(thread.getLooper());
    }

    boolean isRunning() {
        return mDevice != null;
    }

    int getRdiMode() {
        return mRdiMode;
    }

    boolean start(int rdiMode, Callback callback) {
        if (mDevice != null) {
            return switchMode(rdiMode);
        }
        mCallback = callback;
        SystemProperties.set(PROP_PACKAGE, FACE_UNLOCK_PACKAGE);

        mSecCam = new SecCamClient(mContext);
        if (!mSecCam.connect(TA_NAME, TA_BUFFER_SIZE, TIMEOUT_MS)) {
            Log.e(TAG, "Failed to bind seccamservice");
            stop();
            return false;
        }
        if (!openCamera()) {
            stop();
            return false;
        }
        if (!prepareStream(rdiMode) || !beginStream(rdiMode)) {
            stop();
            return false;
        }
        return true;
    }

    /** Switches between the IR and depth stream (HAL codes 301/302). */
    boolean switchMode(int rdiMode) {
        if (mDevice == null) {
            return false;
        }
        if (rdiMode == mRdiMode) {
            return true;
        }
        stopStream();
        if (!prepareStream(rdiMode) || !beginStream(rdiMode)) {
            stop();
            return false;
        }
        return true;
    }

    void stop() {
        stopStream();
        if (mDevice != null) {
            mDevice.close();
            mDevice = null;
        }
        if (mSecCam != null) {
            mSecCam.disconnect();
            mSecCam = null;
        }
        Nodes.write(Nodes.LASER_ENABLE, "0");
        Nodes.write(Nodes.FLOOD_ENABLE, "0");
        SystemProperties.set(PROP_PACKAGE, "");
        mCallback = null;
        mRdiMode = 0;
    }

    private boolean openCamera() {
        CameraManager manager = mContext.getSystemService(CameraManager.class);
        CountDownLatch opened = new CountDownLatch(1);
        CameraDevice[] holder = new CameraDevice[1];
        try {
            manager.openCamera(CAMERA_ID, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    holder[0] = camera;
                    opened.countDown();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    Log.w(TAG, "Camera disconnected");
                    camera.close();
                    opened.countDown();
                    notifyError();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error " + error);
                    camera.close();
                    opened.countDown();
                    notifyError();
                }
            }, mCameraHandler);
            if (!opened.await(TIMEOUT_MS, TimeUnit.MILLISECONDS) || holder[0] == null) {
                Log.e(TAG, "Camera " + CAMERA_ID + " did not open");
                return false;
            }
        } catch (CameraAccessException | SecurityException | InterruptedException e) {
            Log.e(TAG, "Failed to open camera " + CAMERA_ID, e);
            return false;
        }
        mDevice = holder[0];
        return true;
    }

    private boolean prepareStream(int rdiMode) {
        boolean depth = rdiMode == RDI_DEPTH;
        int width = depth ? 400 : 640;
        int height = depth ? 640 : 400;
        mSurface = mSecCam.getSecureCameraSurface(Integer.parseInt(CAMERA_ID), width, height,
                ImageFormat.RAW_SENSOR, 1);
        if (mSurface == null) {
            Log.e(TAG, "No secure surface for " + width + "x" + height);
            return false;
        }
        // Lets seccamservice run its frame thread, which feeds the oplus HAL.
        if (!mSecCam.enableFrameCallback(null, FRAME_CALLBACK_SIZE)) {
            Log.e(TAG, "enableFrameCallback failed");
            return false;
        }

        CountDownLatch configured = new CountDownLatch(1);
        CameraCaptureSession[] holder = new CameraCaptureSession[1];
        try {
            mDevice.createCaptureSession(Collections.singletonList(mSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            holder[0] = session;
                            configured.countDown();
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            Log.e(TAG, "Capture session configuration failed");
                            configured.countDown();
                        }
                    }, mCameraHandler);
            if (!configured.await(TIMEOUT_MS, TimeUnit.MILLISECONDS) || holder[0] == null) {
                return false;
            }
            mSession = holder[0];
        } catch (CameraAccessException | IllegalStateException | InterruptedException e) {
            Log.e(TAG, "Failed to configure the IR stream", e);
            return false;
        }
        return true;
    }

    private boolean beginStream(int rdiMode) {
        boolean depth = rdiMode == RDI_DEPTH;
        // Only one of the two light sources is on, matching the stock DepthCamera.
        Nodes.write(depth ? Nodes.FLOOD_ENABLE : Nodes.LASER_ENABLE, "0");
        Nodes.write(depth ? Nodes.LASER_ENABLE : Nodes.FLOOD_ENABLE, "1");
        try {
            CaptureRequest.Builder builder =
                    mDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(mSurface);
            mSession.setRepeatingRequest(builder.build(), null, mCameraHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "Failed to start the IR stream", e);
            return false;
        }
        mRdiMode = rdiMode;
        Log.i(TAG, "Streaming " + (depth ? "400x640" : "640x400") + " in RDI mode " + rdiMode);
        return true;
    }

    private void stopStream() {
        if (mSession != null) {
            try {
                mSession.stopRepeating();
                mSession.abortCaptures();
            } catch (CameraAccessException | IllegalStateException e) {
                Log.w(TAG, "Failed to stop the capture session: " + e.getMessage());
            }
            mSession.close();
            mSession = null;
        }
        if (mSecCam != null && mSurface != null) {
            mSecCam.disableFrameCallback();
            mSecCam.releaseCaptureSurface();
        }
        mSurface = null;
    }

    private void notifyError() {
        Callback cb = mCallback;
        if (cb != null) {
            cb.onCameraError();
        }
    }
}
