/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.Log;
import android.view.Surface;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Minimal client for com.qualcomm.qti.seccamservice.SecCamService.
 *
 * Protocol taken from the stock ColorOS SecCamServiceClient: a bound Messenger
 * with request/reply messages carrying a Bundle.
 */
final class SecCamClient {
    private static final String TAG = "Face3d/SecCam";

    private static final String SERVICE_PACKAGE = "com.qualcomm.qti.seccamservice";
    private static final String SERVICE_ACTION = "com.qualcomm.qti.seccamservice.SecCamService";

    private static final int MSG_SERVICE_VERSION = 1000;
    private static final int MSG_GET_CAPTURE_SURFACE = 1001;
    private static final int MSG_RELEASE_CAPTURE_SURFACE = 1003;
    private static final int MSG_ENABLE_FRAME_CALLBACK = 1005;
    private static final int MSG_FRAME_CALLBACK = 1006;
    private static final int MSG_DISABLE_FRAME_CALLBACK = 1008;

    public interface FrameListener {
        void onSecureFrame(long surfaceId, long frameNumber, long timeStamp,
                int width, int height, int stride, int format, byte[] returnParams);
    }

    private final Context mContext;
    private final HandlerThread mThread;
    private final Handler mHandler;
    private final Messenger mReplyMessenger;

    private Messenger mService;
    private CountDownLatch mConnectLatch;
    private CountDownLatch mReplyLatch;

    private Surface mCaptureSurface;
    private long mCaptureSurfaceId;
    private boolean mResult;
    private int[] mVersions;
    private FrameListener mFrameListener;
    private int mFrameCount;

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            Log.i(TAG, "onServiceConnected " + name);
            mService = new Messenger(binder);
            mConnectLatch.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            Log.w(TAG, "onServiceDisconnected " + name);
            mService = null;
        }
    };

    public SecCamClient(Context context) {
        mContext = context;
        mThread = new HandlerThread("SecCamClient");
        mThread.start();
        mHandler = new Handler(mThread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                SecCamClient.this.handleReply(msg);
            }
        };
        mReplyMessenger = new Messenger(mHandler);
    }

    private void handleReply(Message msg) {
        Bundle data = msg.getData();
        switch (msg.what) {
            case MSG_SERVICE_VERSION:
                mVersions = new int[] {
                        data.getInt("svc_ver_maj"), data.getInt("svc_ver_min"),
                        data.getInt("jni_ver_maj"), data.getInt("jni_ver_min"),
                        data.getInt("ta_ver_maj"), data.getInt("ta_ver_min"),
                };
                Log.i(TAG, "versions svc=" + mVersions[0] + "." + mVersions[1]
                        + " jni=" + mVersions[2] + "." + mVersions[3]
                        + " ta=" + mVersions[4] + "." + mVersions[5]);
                mReplyLatch.countDown();
                break;
            case MSG_GET_CAPTURE_SURFACE:
                data.setClassLoader(getClass().getClassLoader());
                Parcelable p = data.getParcelable("SURFACE");
                if (p instanceof Surface) {
                    mCaptureSurface = (Surface) p;
                    mCaptureSurfaceId = data.getLong("surfaceId");
                    Log.i(TAG, "got capture surface " + mCaptureSurface
                            + " id=" + mCaptureSurfaceId);
                } else {
                    Log.e(TAG, "no SURFACE in reply, bundle=" + data);
                }
                mReplyLatch.countDown();
                break;
            case MSG_RELEASE_CAPTURE_SURFACE:
            case MSG_ENABLE_FRAME_CALLBACK:
            case MSG_DISABLE_FRAME_CALLBACK:
                mResult = data.getBoolean("result");
                Log.i(TAG, "reply " + msg.what + " result=" + mResult);
                mReplyLatch.countDown();
                break;
            case MSG_FRAME_CALLBACK:
                if (!data.getBoolean("result")) {
                    Log.w(TAG, "frame callback with result=false");
                    break;
                }
                mFrameCount++;
                byte[] params = data.getByteArray("returnParams");
                long surfaceId = data.getLong("surfaceId");
                long frameNumber = data.getLong("frameNumber");
                long timeStamp = data.getLong("timeStamp");
                int w = data.getInt("width");
                int h = data.getInt("height");
                int stride = data.getInt("stride");
                int format = data.getInt("format");
                if (mFrameCount <= 5 || mFrameCount % 30 == 0) {
                    Log.i(TAG, "FRAME #" + mFrameCount + " surfaceId=" + surfaceId
                            + " frame=" + frameNumber + " ts=" + timeStamp
                            + " " + w + "x" + h + " stride=" + stride
                            + " format=" + format
                            + " params=" + (params == null ? "null" : params.length + "B"));
                }
                if (mFrameListener != null) {
                    mFrameListener.onSecureFrame(surfaceId, frameNumber, timeStamp,
                            w, h, stride, format, params);
                }
                break;
            default:
                Log.d(TAG, "unhandled reply " + msg.what + " data=" + data);
                break;
        }
    }

    public boolean connect(String taName, int taBufferSize, long timeoutMs) {
        Intent intent = new Intent(SERVICE_ACTION);
        intent.setPackage(SERVICE_PACKAGE);
        intent.putExtra("TANAME", taName);
        intent.putExtra("TABUFFERSIZE", taBufferSize);
        mConnectLatch = new CountDownLatch(1);
        if (!mContext.bindService(intent, mConnection, Context.BIND_AUTO_CREATE)) {
            Log.e(TAG, "bindService returned false - is seccamservice installed?");
            return false;
        }
        try {
            if (!mConnectLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "bind timed out; the service returns a binder only after"
                        + " the TA was loaded, so this usually means TA load failed");
                return false;
            }
        } catch (InterruptedException e) {
            return false;
        }
        return mService != null;
    }

    public void disconnect() {
        try {
            mContext.unbindService(mConnection);
        } catch (IllegalArgumentException ignored) {
        }
        mThread.quitSafely();
    }

    private boolean send(Message msg, long timeoutMs) {
        if (mService == null) {
            return false;
        }
        msg.replyTo = mReplyMessenger;
        mReplyLatch = new CountDownLatch(1);
        try {
            mService.send(msg);
        } catch (RemoteException e) {
            Log.e(TAG, "send " + msg.what + " failed", e);
            return false;
        }
        try {
            if (!mReplyLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "no reply to " + msg.what);
                return false;
            }
        } catch (InterruptedException e) {
            return false;
        }
        return true;
    }

    public int[] getVersions() {
        mVersions = null;
        send(Message.obtain(null, MSG_SERVICE_VERSION, 0, 0), 3000);
        return mVersions;
    }

    public Surface getSecureCameraSurface(int cameraId, int width, int height,
            int format, int numOfBuffers) {
        Bundle b = new Bundle();
        b.putInt("cameraId", cameraId);
        b.putInt("width", width);
        b.putInt("height", height);
        b.putInt("format", format);
        b.putInt("numOfBuffers", numOfBuffers);
        Message msg = Message.obtain(null, MSG_GET_CAPTURE_SURFACE);
        msg.setData(b);
        mCaptureSurface = null;
        mCaptureSurfaceId = 0;
        send(msg, 5000);
        return mCaptureSurface;
    }

    public long getCaptureSurfaceId() {
        return mCaptureSurfaceId;
    }

    public boolean enableFrameCallback(FrameListener listener, int returnParamsSize) {
        mFrameListener = listener;
        mFrameCount = 0;
        Bundle b = new Bundle();
        b.putInt("timeout", 300);
        b.putLong("cSurfaceId", mCaptureSurfaceId);
        b.putInt("returnParamsSize", returnParamsSize);
        Message msg = Message.obtain(null, MSG_ENABLE_FRAME_CALLBACK);
        msg.setData(b);
        mResult = false;
        send(msg, 5000);
        return mResult;
    }

    public boolean disableFrameCallback() {
        Bundle b = new Bundle();
        b.putInt("timeout", 500);
        b.putLong("cSurfaceId", mCaptureSurfaceId);
        Message msg = Message.obtain(null, MSG_DISABLE_FRAME_CALLBACK);
        msg.setData(b);
        mResult = false;
        send(msg, 5000);
        return mResult;
    }

    public boolean releaseCaptureSurface() {
        Bundle b = new Bundle();
        b.putLong("cSurfaceId", mCaptureSurfaceId);
        Message msg = Message.obtain(null, MSG_RELEASE_CAPTURE_SURFACE);
        msg.setData(b);
        mResult = false;
        send(msg, 5000);
        return mResult;
    }

    public int getFrameCount() {
        return mFrameCount;
    }
}
