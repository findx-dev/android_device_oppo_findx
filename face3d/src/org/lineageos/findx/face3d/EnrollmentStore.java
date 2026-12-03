/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * Enrollment ids per user. The oplus HAL never answers enumerate(), and an
 * empty answer makes the framework drop the user's face, so the service keeps
 * its own record of what it enrolled.
 */
final class EnrollmentStore {
    private static final String PREFS = "enrollments";

    private final SharedPreferences mPrefs;

    EnrollmentStore(Context context) {
        mPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int userId) {
        return "user_" + userId;
    }

    private static String attentionKey(int userId) {
        return "attention_" + userId;
    }

    /**
     * Whether the closed eyes check is on. The oplus HAL accepts the setting
     * but cannot report it back, and forgets it when it restarts.
     */
    synchronized boolean getAttention(int userId) {
        return mPrefs.getBoolean(attentionKey(userId), true);
    }

    synchronized void setAttention(int userId, boolean enabled) {
        mPrefs.edit().putBoolean(attentionKey(userId), enabled).commit();
    }

    synchronized int[] get(int userId) {
        Set<String> ids = mPrefs.getStringSet(key(userId), new HashSet<>());
        int[] out = new int[ids.size()];
        int i = 0;
        for (String id : ids) {
            out[i++] = Integer.parseInt(id);
        }
        return out;
    }

    synchronized void add(int userId, int faceId) {
        Set<String> ids = new HashSet<>(mPrefs.getStringSet(key(userId), new HashSet<>()));
        ids.add(Integer.toString(faceId));
        mPrefs.edit().putStringSet(key(userId), ids).commit();
    }

    synchronized void remove(int userId, int[] faceIds) {
        Set<String> ids = new HashSet<>(mPrefs.getStringSet(key(userId), new HashSet<>()));
        for (int id : faceIds) {
            if (id == 0) {
                ids.clear();
                break;
            }
            ids.remove(Integer.toString(id));
        }
        mPrefs.edit().putStringSet(key(userId), ids).commit();
    }

    synchronized void set(int userId, int[] faceIds) {
        Set<String> ids = new HashSet<>();
        for (int id : faceIds) {
            if (id != 0) ids.add(Integer.toString(id));
        }
        mPrefs.edit().putStringSet(key(userId), ids).commit();
    }
}
