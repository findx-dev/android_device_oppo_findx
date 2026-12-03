/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.util.Log;

import java.io.FileOutputStream;
import java.io.IOException;

/** Kernel nodes of the structured light module (lm3643 flood, lm3644 laser). */
final class Nodes {
    private static final String TAG = "Face3d/Nodes";

    /** IR flood illuminator, used in RDI IR mode. */
    static final String FLOOD_ENABLE = "/proc/lm3643_enable";
    /** Laser dot projector, used in RDI depth mode. */
    static final String LASER_ENABLE = "/proc/lm3644_enable";
    /** Laser drive current; also used to switch the laser off for eye safety. */
    static final String LASER_POWER = "/proc/lm3644_power";
    /** Temperature compensation trigger of the projector. */
    static final String TEMPERATURE_COMPENSATION = "/proc/oppo_face_common/face_ntc_svc";
    /** Written with 0 once the DOE is known to be broken. */
    static final String DOE_SECURITY = "/proc/ldmp_doe_security";

    static final String LASER_POWER_1A = "1000000";
    static final String LASER_POWER_500MA = "500000";
    static final String LASER_POWER_OFF = "11";

    private Nodes() {}

    static boolean write(String path, String value) {
        try (FileOutputStream out = new FileOutputStream(path)) {
            out.write(value.getBytes());
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + value + " to " + path + ": " + e.getMessage());
            return false;
        }
    }
}
