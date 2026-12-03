/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * The pop-up module holding the IR camera and the projectors. The camera
 * helper only raises it for cameras it is told about, which does not include
 * system cameras such as the IR one, so face unlock asks for it explicitly.
 */
final class Slider {
    private static final String TAG = "Face3d/Slider";

    private static final ComponentName HELPER = new ComponentName(
            "org.lineageos.camerahelper", "org.lineageos.camerahelper.CameraMotorService");
    private static final String ACTION_FACE_UNLOCK = "org.lineageos.camerahelper.FACE_UNLOCK";
    private static final String EXTRA_ACTIVE = "active";

    private final Context mContext;

    Slider(Context context) {
        mContext = context;
    }

    /** Asks the camera helper to raise the module. */
    void raise() {
        request(true);
    }

    /** Lets the camera helper lower the module again. */
    void release() {
        request(false);
    }

    private void request(boolean active) {
        try {
            mContext.startService(new Intent(ACTION_FACE_UNLOCK)
                    .setComponent(HELPER)
                    .putExtra(EXTRA_ACTIVE, active));
        } catch (IllegalStateException | SecurityException e) {
            Log.e(TAG, "Failed to reach the camera helper", e);
        }
    }
}
