/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.app.Application;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

/**
 * Persistent system app hosting the face IFace service. It lives in an app
 * rather than a native vendor HAL because the structured light pipeline needs
 * camera2 and seccamservice, as on stock where it ran in system_server.
 *
 * An app cannot be a HAL server domain, so face3d-binder fetches the IFace
 * binder from here and registers it as android.hardware.biometrics.face.IFace/default.
 * IFace is VINTF stable and servicemanager only accepts it under its declared
 * name, hence the plain binder in between.
 */
public class FaceApp extends Application {
    private static final String TAG = "Face3d";
    private static final String SERVICE = "org.lineageos.findx.face3d.IFace";

    /** Must match face3d-binder. */
    private static final int TRANSACTION_GET_FACE = IBinder.FIRST_CALL_TRANSACTION;

    @Override
    public void onCreate() {
        super.onCreate();
        ServiceManager.addService(SERVICE, new FaceProvider(new FaceHal(this)));
        Log.i(TAG, "Published " + SERVICE);
    }

    private static final class FaceProvider extends Binder {
        private final IBinder mFace;

        FaceProvider(IBinder face) {
            mFace = face;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != TRANSACTION_GET_FACE) {
                return super.onTransact(code, data, reply, flags);
            }
            if (Binder.getCallingUid() != Process.SYSTEM_UID) {
                throw new SecurityException("Only face3d-binder may fetch the face HAL");
            }
            reply.writeStrongBinder(mFace);
            return true;
        }
    }
}
