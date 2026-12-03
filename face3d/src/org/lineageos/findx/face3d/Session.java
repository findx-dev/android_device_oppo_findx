/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.hardware.biometrics.common.ICancellationSignal;
import android.hardware.biometrics.common.OperationContext;
import android.hardware.biometrics.face.AcquiredInfo;
import android.hardware.biometrics.face.AuthenticationFrame;
import android.hardware.biometrics.face.BaseFrame;
import android.hardware.biometrics.face.EnrollmentFrame;
import android.hardware.biometrics.face.EnrollmentStageConfig;
import android.hardware.biometrics.face.Error;
import android.hardware.biometrics.face.FaceEnrollOptions;
import android.hardware.biometrics.face.Feature;
import android.hardware.biometrics.face.ISession;
import android.hardware.biometrics.face.ISessionCallback;
import android.hardware.common.NativeHandle;
import android.hardware.keymaster.HardwareAuthToken;
import android.os.Handler;
import android.os.RemoteException;
import android.util.Log;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;

import vendor.oplus.hardware.biometrics.face.V1_0.FaceAcquiredInfo;
import vendor.oplus.hardware.biometrics.face.V1_0.FaceError;
import vendor.oplus.hardware.biometrics.face.V1_0.SwitchType;
import vendor.oplus.hardware.biometrics.face.V1_0.IBiometricsFace;

/** AIDL face session backed by the oplus face HAL and the secure IR camera. */
final class Session extends ISession.Stub implements OplusDaemon.Listener {
    private static final String TAG = "Face3d/Session";

    /** ClientMode of the oplus HAL. */
    private static final int MODE_ENROLL = 1;
    private static final int MODE_AUTHEN = 2;

    private static final int ENROLL_TIMEOUT_SEC = 75;
    private static final int CHALLENGE_TIMEOUT_SEC = 600;
    /** The HAL retries by itself; a failure is final after this many tries. */
    private static final int MAX_RETRY_TIMES = 5;
    private static final long LOCKOUT_TIMED_MS = 30000;
    /** The HAL stays silent on enumerate/remove when there is nothing to report. */
    private static final long CALLBACK_TIMEOUT_MS = 1000;

    private enum Op { NONE, ENROLL, AUTHENTICATE }

    private final int mUserId;
    private final ISessionCallback mCb;
    private final Handler mHandler;
    private final OplusDaemon mDaemon;
    private final IrCamera mCamera;
    private final PreviewCamera mPreview;
    private final Slider mSlider;
    private final LaserGuard mGuard;
    private final EnrollmentStore mStore;

    private Op mOp = Op.NONE;
    private long mOperationId;
    private boolean mClosed;

    private int[] mPendingRemoval;
    /** A cleanup remove issued before enrolling, its result is not for the framework. */
    private boolean mDroppingLeftovers;
    private final Runnable mEnumerateTimeout = this::onEnumerateTimeout;
    private final Runnable mRemoveTimeout = this::onRemoveTimeout;

    Session(int userId, ISessionCallback cb, Handler handler, OplusDaemon daemon,
            IrCamera camera, PreviewCamera preview, Slider slider, LaserGuard guard,
            EnrollmentStore store) {
        mUserId = userId;
        mCb = cb;
        mHandler = handler;
        mDaemon = daemon;
        mCamera = camera;
        mPreview = preview;
        mSlider = slider;
        mGuard = guard;
        mStore = store;
    }

    // ---- ISession ----

    @Override
    public void generateChallenge() {
        mHandler.post(() -> {
            IBiometricsFace hal = mDaemon.get();
            try {
                long challenge = hal != null ? hal.generateChallenge(CHALLENGE_TIMEOUT_SEC) : 0;
                mCb.onChallengeGenerated(challenge);
            } catch (RemoteException e) {
                Log.e(TAG, "generateChallenge failed", e);
            }
        });
    }

    @Override
    public void revokeChallenge(long challenge) {
        mHandler.post(() -> {
            IBiometricsFace hal = mDaemon.get();
            try {
                if (hal != null) hal.revokeChallenge();
                mCb.onChallengeRevoked(challenge);
            } catch (RemoteException e) {
                Log.e(TAG, "revokeChallenge failed", e);
            }
        });
    }

    @Override
    public EnrollmentStageConfig[] getEnrollmentConfig(byte enrollmentType) {
        return new EnrollmentStageConfig[0];
    }

    @Override
    public ICancellationSignal enroll(HardwareAuthToken hat, byte type, byte[] features,
            NativeHandle previewSurface) {
        // Only the Surface from enrollWithOptions() is usable from Java.
        return enroll(hat, features, null);
    }

    private ICancellationSignal enroll(HardwareAuthToken hat, byte[] features, Surface preview) {
        mHandler.post(() -> startEnroll(hat, features, preview));
        return cancellationSignal();
    }

    @Override
    public ICancellationSignal authenticate(long operationId) {
        mHandler.post(() -> startAuthenticate(operationId));
        return cancellationSignal();
    }

    @Override
    public ICancellationSignal detectInteraction() {
        mHandler.post(() -> sendError(Error.UNABLE_TO_PROCESS, 0));
        return cancellationSignal();
    }

    @Override
    public void enumerateEnrollments() {
        mHandler.post(() -> {
            IBiometricsFace hal = mDaemon.get();
            try {
                if (hal == null || hal.enumerate() != 0) {
                    mCb.onEnrollmentsEnumerated(new int[0]);
                } else {
                    mHandler.removeCallbacks(mEnumerateTimeout);
                    mHandler.postDelayed(mEnumerateTimeout, CALLBACK_TIMEOUT_MS);
                }
            } catch (RemoteException e) {
                Log.e(TAG, "enumerate failed", e);
            }
        });
    }

    @Override
    public void removeEnrollments(int[] enrollmentIds) {
        mHandler.post(() -> {
            IBiometricsFace hal = mDaemon.get();
            try {
                if (hal == null) {
                    sendError(Error.UNABLE_TO_REMOVE, 0);
                    return;
                }
                for (int id : enrollmentIds) {
                    if (hal.remove(mUserId, id) != 0) {
                        Log.w(TAG, "remove " + id + " failed");
                    }
                }
                mPendingRemoval = enrollmentIds;
                mHandler.removeCallbacks(mRemoveTimeout);
                mHandler.postDelayed(mRemoveTimeout, CALLBACK_TIMEOUT_MS);
            } catch (RemoteException e) {
                Log.e(TAG, "remove failed", e);
            }
        });
    }

    @Override
    public void getFeatures() {
        mHandler.post(() -> {
            // The HAL's getFeature() always returns 0, so the setting is kept here.
            byte[] features = new byte[0];
            if (mStore.get(mUserId).length > 0 && mStore.getAttention(mUserId)) {
                features = new byte[] { Feature.REQUIRE_ATTENTION };
            }
            try {
                mCb.onFeaturesRetrieved(features);
            } catch (RemoteException e) {
                Log.e(TAG, "onFeaturesRetrieved failed", e);
            }
        });
    }

    @Override
    public void setFeature(HardwareAuthToken hat, byte feature, boolean enabled) {
        mHandler.post(() -> {
            int[] ids = mStore.get(mUserId);
            IBiometricsFace hal = mDaemon.get();
            if (feature != Feature.REQUIRE_ATTENTION || ids.length == 0 || hal == null) {
                sendError(Error.UNABLE_TO_PROCESS, 0);
                return;
            }
            try {
                // Stock drives the closed eyes check through this switch, the
                // HAL's setFeature() accepts the call but does nothing.
                int result = hal.updateSettingSwitchStatus(SwitchType.TYPE_CLOSE_EYE_DETECT,
                        enabled);
                if (result != 0) {
                    Log.e(TAG, "updateSettingSwitchStatus failed: " + result);
                    sendError(Error.UNABLE_TO_PROCESS, 0);
                    return;
                }
                mStore.setAttention(mUserId, enabled);
                mCb.onFeatureSet(feature);
            } catch (RemoteException e) {
                Log.e(TAG, "updateSettingSwitchStatus failed", e);
                sendError(Error.UNABLE_TO_PROCESS, 0);
            }
        });
    }

    @Override
    public void getAuthenticatorId() {
        mHandler.post(() -> {
            try {
                mCb.onAuthenticatorIdRetrieved(authenticatorId());
            } catch (RemoteException e) {
                Log.e(TAG, "onAuthenticatorIdRetrieved failed", e);
            }
        });
    }

    @Override
    public void invalidateAuthenticatorId() {
        mHandler.post(() -> {
            try {
                mCb.onAuthenticatorIdInvalidated(authenticatorId());
            } catch (RemoteException e) {
                Log.e(TAG, "onAuthenticatorIdInvalidated failed", e);
            }
        });
    }

    @Override
    public void resetLockout(HardwareAuthToken hat) {
        mHandler.post(() -> {
            IBiometricsFace hal = mDaemon.get();
            try {
                if (hal != null) hal.resetLockout(Hat.toBytes(hat));
                mCb.onLockoutCleared();
            } catch (RemoteException e) {
                Log.e(TAG, "resetLockout failed", e);
            }
        });
    }

    @Override
    public void close() {
        mHandler.post(() -> {
            finishOperation();
            mClosed = true;
            try {
                mCb.onSessionClosed();
            } catch (RemoteException e) {
                Log.e(TAG, "onSessionClosed failed", e);
            }
        });
    }

    @Override
    public ICancellationSignal authenticateWithContext(long operationId,
            OperationContext context) {
        return authenticate(operationId);
    }

    @Override
    public ICancellationSignal enrollWithContext(HardwareAuthToken hat, byte type,
            byte[] features, NativeHandle previewSurface, OperationContext context) {
        return enroll(hat, type, features, previewSurface);
    }

    @Override
    public ICancellationSignal detectInteractionWithContext(OperationContext context) {
        return detectInteraction();
    }

    @Override
    public void onContextChanged(OperationContext context) {}

    @Override
    public ICancellationSignal enrollWithOptions(FaceEnrollOptions options) {
        return enroll(options.hardwareAuthToken, options.features, options.surfacePreview);
    }

    @Override
    public String getInterfaceHash() {
        return ISession.HASH;
    }

    @Override
    public int getInterfaceVersion() {
        return ISession.VERSION;
    }

    // ---- operations ----

    private ICancellationSignal cancellationSignal() {
        return new ICancellationSignal.Stub() {
            @Override
            public void cancel() {
                mHandler.post(Session.this::cancelOperation);
            }

            @Override
            public String getInterfaceHash() {
                return ICancellationSignal.HASH;
            }

            @Override
            public int getInterfaceVersion() {
                return ICancellationSignal.VERSION;
            }
        };
    }

    private void startEnroll(HardwareAuthToken hat, byte[] features, Surface preview) {
        if (!beginOperation(Op.ENROLL)) {
            return;
        }
        IBiometricsFace hal = mDaemon.get();
        try {
            if (mStore.get(mUserId).length == 0) {
                // Nothing the framework knows about; drop leftovers in the HAL.
                mDroppingLeftovers = true;
                hal.remove(mUserId, 0);
            }
            int result = hal.enroll(Hat.toBytes(hat), mUserId, ENROLL_TIMEOUT_SEC,
                    new ArrayList<>());
            if (result != 0) {
                Log.e(TAG, "HAL enroll failed: " + result);
                failOperation(Error.UNABLE_TO_PROCESS);
                return;
            }
            hal.verifyFace(MODE_ENROLL, IrCamera.RDI_IR);
        } catch (RemoteException e) {
            Log.e(TAG, "enroll failed", e);
            failOperation(Error.HW_UNAVAILABLE);
            return;
        }
        mPreview.start(preview);
        if (!startCamera()) {
            failOperation(Error.HW_UNAVAILABLE);
        }
    }

    private void startAuthenticate(long operationId) {
        if (!beginOperation(Op.AUTHENTICATE)) {
            return;
        }
        mOperationId = operationId;
        IBiometricsFace hal = mDaemon.get();
        try {
            hal.verifyFace(MODE_AUTHEN, IrCamera.RDI_IR);
        } catch (RemoteException e) {
            Log.e(TAG, "verifyFace failed", e);
            failOperation(Error.HW_UNAVAILABLE);
            return;
        }
        if (!startCamera()) {
            failOperation(Error.HW_UNAVAILABLE);
            return;
        }
        // Stock FaceService starts the HAL authentication once the camera is open.
        try {
            int result = hal.authenticate(operationId, mUserId, 0);
            if (result != 0) {
                Log.e(TAG, "HAL authenticate failed: " + result);
                failOperation(Error.UNABLE_TO_PROCESS);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "authenticate failed", e);
            failOperation(Error.HW_UNAVAILABLE);
        }
    }

    private boolean beginOperation(Op op) {
        if (mClosed) {
            return false;
        }
        if (mOp != Op.NONE) {
            Log.w(TAG, "Operation " + mOp + " still running, replacing it with " + op);
            finishOperation();
        }
        if (mDaemon.get() == null) {
            sendError(Error.HW_UNAVAILABLE, 0);
            return false;
        }
        if (mGuard.isDoeBroken()) {
            Log.e(TAG, "DOE is broken, refusing " + op);
            sendError(Error.HW_UNAVAILABLE, 0);
            return false;
        }
        mOp = op;
        return true;
    }

    private boolean startCamera() {
        // Stream right away as stock does: the HAL skips the frames taken while
        // the module is still rising, which beats waiting for it to be out.
        mSlider.raise();
        mGuard.start();
        return mCamera.start(IrCamera.RDI_IR, () -> mHandler.post(() -> {
            if (mOp != Op.NONE) {
                Log.e(TAG, "IR camera failed during " + mOp);
                failOperation(Error.HW_UNAVAILABLE);
            }
        }));
    }

    private void cancelOperation() {
        if (mOp == Op.NONE) {
            return;
        }
        IBiometricsFace hal = mDaemon.get();
        try {
            if (hal != null) hal.cancel();
        } catch (RemoteException e) {
            Log.w(TAG, "cancel failed", e);
        }
        finishOperation();
        sendError(Error.CANCELED, 0);
    }

    private void failOperation(byte error) {
        finishOperation();
        sendError(error, 0);
    }

    private void finishOperation() {
        mPreview.stop();
        if (mCamera.isRunning()) {
            mCamera.stop();
        }
        mSlider.release();
        mGuard.stop();
        mOp = Op.NONE;
    }

    private long authenticatorId() {
        IBiometricsFace hal = mDaemon.get();
        try {
            return hal != null ? hal.getAuthenticatorId() : 0;
        } catch (RemoteException e) {
            Log.e(TAG, "getAuthenticatorId failed", e);
            return 0;
        }
    }

    private void sendError(byte error, int vendorCode) {
        try {
            mCb.onError(error, vendorCode);
        } catch (RemoteException e) {
            Log.e(TAG, "onError failed", e);
        }
    }

    private void onEnumerateTimeout() {
        int[] ids = mStore.get(mUserId);
        Log.d(TAG, "No onEnumerate from the HAL, reporting " + ids.length + " stored enrollments");
        try {
            mCb.onEnrollmentsEnumerated(ids);
        } catch (RemoteException e) {
            Log.e(TAG, "onEnrollmentsEnumerated failed", e);
        }
    }

    private void onRemoveTimeout() {
        Log.d(TAG, "No onRemoved from the HAL, confirming the removal");
        int[] ids = mPendingRemoval != null ? mPendingRemoval : new int[0];
        mPendingRemoval = null;
        mStore.remove(mUserId, ids);
        try {
            mCb.onEnrollmentsRemoved(ids);
        } catch (RemoteException e) {
            Log.e(TAG, "onEnrollmentsRemoved failed", e);
        }
    }

    // ---- OplusDaemon.Listener ----

    @Override
    public void onEnrollResult(int faceId, int userId, int remaining) {
        if (mOp != Op.ENROLL) {
            return;
        }
        try {
            mCb.onEnrollmentProgress(faceId, remaining);
        } catch (RemoteException e) {
            Log.e(TAG, "onEnrollmentProgress failed", e);
        }
        if (remaining == 0) {
            if (faceId != 0) {
                mStore.add(mUserId, faceId);
            }
            finishOperation();
        }
    }

    @Override
    public void onAuthenticated(int faceId, int userId, int retryTimes, List<Byte> token) {
        if (mOp != Op.AUTHENTICATE) {
            return;
        }
        boolean done = faceId != 0 || retryTimes >= MAX_RETRY_TIMES;
        if (!done) {
            return;
        }
        // Report first, closing the cameras takes a while and the keyguard is waiting.
        try {
            if (faceId != 0) {
                mCb.onAuthenticationSucceeded(faceId, Hat.fromBytes(token));
            } else {
                mCb.onAuthenticationFailed();
            }
        } catch (RemoteException e) {
            Log.e(TAG, "authentication callback failed", e);
        }
        finishOperation();
    }

    @Override
    public void onAcquired(int userId, int acquiredInfo, int vendorCode) {
        if (acquiredInfo == OplusDaemon.ACQUIRED_SWITCH_TO_IR
                || acquiredInfo == OplusDaemon.ACQUIRED_SWITCH_TO_DEPTH) {
            switchRdiMode(acquiredInfo == OplusDaemon.ACQUIRED_SWITCH_TO_IR
                    ? IrCamera.RDI_IR : IrCamera.RDI_DEPTH);
            return;
        }
        BaseFrame frame = new BaseFrame();
        frame.acquiredInfo = mapAcquired(acquiredInfo);
        frame.vendorCode = frame.acquiredInfo == AcquiredInfo.VENDOR
                ? (vendorCode != 0 ? vendorCode : acquiredInfo) : vendorCode;
        try {
            if (mOp == Op.ENROLL) {
                EnrollmentFrame enrollFrame = new EnrollmentFrame();
                enrollFrame.data = frame;
                mCb.onEnrollmentFrame(enrollFrame);
            } else if (mOp == Op.AUTHENTICATE) {
                AuthenticationFrame authFrame = new AuthenticationFrame();
                authFrame.data = frame;
                mCb.onAuthenticationFrame(authFrame);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "frame callback failed", e);
        }
    }

    private void switchRdiMode(int rdiMode) {
        if (mOp == Op.NONE || !mCamera.isRunning()) {
            return;
        }
        Log.i(TAG, "HAL asks for RDI mode " + rdiMode);
        if (!mCamera.switchMode(rdiMode)) {
            failOperation(Error.HW_UNAVAILABLE);
            return;
        }
        mGuard.setLaserRunning(rdiMode == IrCamera.RDI_DEPTH);
        IBiometricsFace hal = mDaemon.get();
        try {
            if (hal != null) {
                hal.verifyFace(mOp == Op.ENROLL ? MODE_ENROLL : MODE_AUTHEN, rdiMode);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "verifyFace failed", e);
        }
    }

    @Override
    public void onError(int userId, int error, int vendorCode) {
        if (mDroppingLeftovers && error == FaceError.UNABLE_TO_REMOVE) {
            // Nothing was left to drop; it must not abort the enrollment.
            mDroppingLeftovers = false;
            Log.d(TAG, "No leftover templates to remove");
            return;
        }
        if (error == FaceError.LOCKOUT) {
            finishOperation();
            sendLockoutTimed(LOCKOUT_TIMED_MS);
            return;
        }
        if (error == FaceError.LOCKOUT_PERMANENT) {
            finishOperation();
            try {
                mCb.onLockoutPermanent();
            } catch (RemoteException e) {
                Log.e(TAG, "onLockoutPermanent failed", e);
            }
            return;
        }
        boolean wasCanceled = mOp == Op.NONE && error == FaceError.CANCELED;
        finishOperation();
        if (!wasCanceled) {
            sendError(mapError(error), vendorCode);
        }
    }

    @Override
    public void onRemoved(int[] faceIds, int userId) {
        if (mDroppingLeftovers) {
            mDroppingLeftovers = false;
            return;
        }
        mHandler.removeCallbacks(mRemoveTimeout);
        if (faceIds.length == 0 && mPendingRemoval != null) {
            // The oplus HAL confirms a removal with an empty list.
            faceIds = mPendingRemoval;
        }
        mPendingRemoval = null;
        mStore.remove(mUserId, faceIds);
        try {
            mCb.onEnrollmentsRemoved(faceIds);
        } catch (RemoteException e) {
            Log.e(TAG, "onEnrollmentsRemoved failed", e);
        }
    }

    @Override
    public void onEnumerate(int[] faceIds, int userId) {
        mHandler.removeCallbacks(mEnumerateTimeout);
        mStore.set(mUserId, faceIds);
        try {
            mCb.onEnrollmentsEnumerated(faceIds);
        } catch (RemoteException e) {
            Log.e(TAG, "onEnrollmentsEnumerated failed", e);
        }
    }

    @Override
    public void onLockoutChanged(long duration) {
        try {
            if (duration == 0) {
                mCb.onLockoutCleared();
            } else if (duration == Long.MAX_VALUE) {
                mCb.onLockoutPermanent();
            } else {
                mCb.onLockoutTimed(duration);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "lockout callback failed", e);
        }
    }

    private void sendLockoutTimed(long duration) {
        try {
            mCb.onLockoutTimed(duration);
        } catch (RemoteException e) {
            Log.e(TAG, "onLockoutTimed failed", e);
        }
    }

    @Override
    public void onExtraTask(int type, int info) {
        IBiometricsFace hal = mDaemon.get();
        switch (type) {
            case OplusDaemon.TASK_DEPTH_TOO_NEAR:
                mGuard.onDepthDistance(info);
                break;
            case OplusDaemon.TASK_DOE_CHECK_RESULT:
                mGuard.onDoeCheckResult(info != 0);
                break;
            case OplusDaemon.TASK_START_DOE_CHECK:
                mHandler.postDelayed(() -> {
                    try {
                        if (hal != null) hal.startFaceDoeCheck();
                    } catch (RemoteException e) {
                        Log.e(TAG, "startFaceDoeCheck failed", e);
                    }
                }, 100);
                break;
            default:
                break;
        }
    }

    @Override
    public void onDaemonDied() {
        if (mOp != Op.NONE) {
            failOperation(Error.HW_UNAVAILABLE);
        }
    }

    // ---- mapping ----

    private static byte mapAcquired(int info) {
        switch (info) {
            case FaceAcquiredInfo.GOOD: return AcquiredInfo.GOOD;
            case FaceAcquiredInfo.INSUFFICIENT: return AcquiredInfo.INSUFFICIENT;
            case FaceAcquiredInfo.TOO_BRIGHT: return AcquiredInfo.TOO_BRIGHT;
            case FaceAcquiredInfo.TOO_DARK: return AcquiredInfo.TOO_DARK;
            case FaceAcquiredInfo.TOO_CLOSE: return AcquiredInfo.TOO_CLOSE;
            case FaceAcquiredInfo.TOO_FAR: return AcquiredInfo.TOO_FAR;
            case FaceAcquiredInfo.FACE_TOO_HIGH: return AcquiredInfo.FACE_TOO_HIGH;
            case FaceAcquiredInfo.FACE_TOO_LOW: return AcquiredInfo.FACE_TOO_LOW;
            case FaceAcquiredInfo.FACE_TOO_RIGHT: return AcquiredInfo.FACE_TOO_RIGHT;
            case FaceAcquiredInfo.FACE_TOO_LEFT: return AcquiredInfo.FACE_TOO_LEFT;
            case FaceAcquiredInfo.POOR_GAZE: return AcquiredInfo.POOR_GAZE;
            case FaceAcquiredInfo.NOT_DETECTED: return AcquiredInfo.NOT_DETECTED;
            case FaceAcquiredInfo.TOO_MUCH_MOTION: return AcquiredInfo.TOO_MUCH_MOTION;
            case FaceAcquiredInfo.RECALIBRATE: return AcquiredInfo.RECALIBRATE;
            case FaceAcquiredInfo.TOO_DIFFERENT: return AcquiredInfo.TOO_DIFFERENT;
            case FaceAcquiredInfo.TOO_SIMILAR: return AcquiredInfo.TOO_SIMILAR;
            case FaceAcquiredInfo.PAN_TOO_EXTREME: return AcquiredInfo.PAN_TOO_EXTREME;
            case FaceAcquiredInfo.TILT_TOO_EXTREME: return AcquiredInfo.TILT_TOO_EXTREME;
            case FaceAcquiredInfo.ROLL_TOO_EXTREME: return AcquiredInfo.ROLL_TOO_EXTREME;
            case FaceAcquiredInfo.FACE_OBSCURED: return AcquiredInfo.FACE_OBSCURED;
            case FaceAcquiredInfo.START: return AcquiredInfo.START;
            case FaceAcquiredInfo.SENSOR_DIRTY: return AcquiredInfo.SENSOR_DIRTY;
            default: return AcquiredInfo.VENDOR;
        }
    }

    private static byte mapError(int error) {
        switch (error) {
            case FaceError.HW_UNAVAILABLE: return Error.HW_UNAVAILABLE;
            case FaceError.UNABLE_TO_PROCESS: return Error.UNABLE_TO_PROCESS;
            case FaceError.TIMEOUT: return Error.TIMEOUT;
            case FaceError.NO_SPACE: return Error.NO_SPACE;
            case FaceError.CANCELED: return Error.CANCELED;
            case FaceError.UNABLE_TO_REMOVE: return Error.UNABLE_TO_REMOVE;
            default: return Error.VENDOR;
        }
    }
}
