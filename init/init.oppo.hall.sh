#! /vendor/bin/sh
#
# Copyright (C) 2026 The LineageOS Project
#
# SPDX-License-Identifier: Apache-2.0
#

# Six little-endian signed 32-bit integers at offset 0x434000.
RESERVE_PARTITION="/dev/block/platform/soc/1d84000.ufshc/by-name/opporeserve1"
CALIBRATION_OFFSET=$((0x434000))
CALIBRATION_SIZE=24
DEFAULT_CALIBRATION="170,170,480,0,0,480"
HALL_CALIBRATION_PATH="/sys/class/motor/hall_calibration"

LOG_TAG="oppo-hall"

log_i() {
    log -t "$LOG_TAG" -p i "$*" 2>/dev/null
}

log_w() {
    log -t "$LOG_TAG" -p w "$*" 2>/dev/null
}

[ -w "$HALL_CALIBRATION_PATH" ] || {
    log_w "$HALL_CALIBRATION_PATH is not writable"
    exit 0
}

if [ -r "$RESERVE_PARTITION" ]; then
    CALIBRATION_VALUES=$(
        od -An -t d4 -j "$CALIBRATION_OFFSET" \
            -N "$CALIBRATION_SIZE" -v "$RESERVE_PARTITION" 2>/dev/null
    )
    set -- $CALIBRATION_VALUES
    log_i "read calibration ($# values): $*"
else
    set --
    log_w "$RESERVE_PARTITION is not readable"
fi

is_valid=1
if [ "$#" -ne 6 ]; then
    is_valid=0
else
    has_positive=0
    for value in "$@"; do
        case "$value" in
            ''|*[!0-9-]*)
                is_valid=0
                break
                ;;
            -*)
                case "${value#-}" in
                    ''|*[!0-9]*)
                        is_valid=0
                        break
                        ;;
                esac
                ;;
        esac
        if ! [ "$value" -eq "$value" ] 2>/dev/null; then
            is_valid=0
            break
        fi
        [ "$value" -gt 0 ] && has_positive=1
    done
    [ "$has_positive" -eq 1 ] || is_valid=0
fi

if [ "$is_valid" -eq 1 ]; then
    HALL_CALIBRATION="$1,$2,$3,$4,$5,$6"
else
    HALL_CALIBRATION="$DEFAULT_CALIBRATION"
    log_w "invalid calibration data, using default"
fi

if ! echo "$HALL_CALIBRATION" > "$HALL_CALIBRATION_PATH"; then
    log_w "failed to write $HALL_CALIBRATION_PATH"
    exit 1
fi

log_i "applied calibration: $HALL_CALIBRATION"
