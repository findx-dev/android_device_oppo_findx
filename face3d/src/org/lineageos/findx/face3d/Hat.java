/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.findx.face3d;

import android.hardware.keymaster.HardwareAuthToken;
import android.hardware.keymaster.Timestamp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Conversion between the AIDL HardwareAuthToken and the packed hw_auth_token_t
 * the OPPO face HAL and TA exchange.
 *
 * Layout (69 bytes): version u8, challenge u64, user_id u64, authenticator_id u64
 * (host order), authenticator_type u32 and timestamp u64 (network order), hmac[32].
 */
final class Hat {
    static final int SIZE = 69;
    private static final int HMAC_SIZE = 32;

    private Hat() {}

    static ArrayList<Byte> toBytes(HardwareAuthToken hat) {
        ByteBuffer buf = ByteBuffer.allocate(SIZE);
        buf.put((byte) 0);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(hat.challenge);
        buf.putLong(hat.userId);
        buf.putLong(hat.authenticatorId);
        buf.order(ByteOrder.BIG_ENDIAN);
        buf.putInt(hat.authenticatorType);
        buf.putLong(hat.timestamp != null ? hat.timestamp.milliSeconds : 0);
        byte[] mac = hat.mac != null ? hat.mac : new byte[0];
        for (int i = 0; i < HMAC_SIZE; i++) {
            buf.put(i < mac.length ? mac[i] : 0);
        }
        ArrayList<Byte> out = new ArrayList<>(SIZE);
        for (byte b : buf.array()) {
            out.add(b);
        }
        return out;
    }

    static HardwareAuthToken fromBytes(List<Byte> bytes) {
        HardwareAuthToken hat = new HardwareAuthToken();
        hat.timestamp = new Timestamp();
        hat.mac = new byte[HMAC_SIZE];
        if (bytes == null || bytes.size() < SIZE) {
            return hat;
        }
        byte[] raw = new byte[SIZE];
        for (int i = 0; i < SIZE; i++) {
            raw[i] = bytes.get(i);
        }
        ByteBuffer buf = ByteBuffer.wrap(raw);
        buf.get(); // version
        buf.order(ByteOrder.LITTLE_ENDIAN);
        hat.challenge = buf.getLong();
        hat.userId = buf.getLong();
        hat.authenticatorId = buf.getLong();
        buf.order(ByteOrder.BIG_ENDIAN);
        hat.authenticatorType = buf.getInt();
        hat.timestamp.milliSeconds = buf.getLong();
        buf.get(hat.mac);
        return hat;
    }
}
