#!/usr/bin/env -S PYTHONPATH=../../../tools/extract-utils python3
#
# SPDX-FileCopyrightText: 2024 The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

import struct

import extract_utils.tools

extract_utils.tools.DEFAULT_PATCHELF_VERSION = '0_9'

from extract_utils.fixups_blob import (
    blob_fixup,
    blob_fixups_user_type,
)
from extract_utils.fixups_lib import (
    lib_fixups,
    lib_fixups_user_type,
)
from extract_utils.main import (
    ExtractUtils,
    ExtractUtilsModule,
)

namespace_imports = [
    'device/oppo/findx',
    'hardware/qcom-caf/sdm845',
    'hardware/qcom-caf/wlan',
    'vendor/qcom/opensource/commonsys-intf/display',
    'vendor/qcom/opensource/commonsys/display',
    'vendor/qcom/opensource/dataservices',
    'vendor/qcom/opensource/display',
]


def lib_fixup_vendor_suffix(lib: str, partition: str, *args, **kwargs):
    return f'{lib}_{partition}' if partition == 'vendor' else None


def lib_fixup_system_ext_suffix(lib: str, partition: str, *args, **kwargs):
    return f'{lib}_{partition}' if partition == 'system_ext' else None


def pp_parse(data):
    # ParameterParser V1.1 binary: 64-byte descriptors {id, name[48], ?, offset, size}
    for name in (b'cameraModuleData', b'sensorDriverData'):
        table = data.find(name) - 4
        header = data.find(struct.pack('<I', table), 0x20, 0x100) if table > 0 else -1
        if header > 0:
            break
    size, _, base, _ = struct.unpack_from('<4I', data, header + 4)
    desc = {}
    for o in range(table, table + size, 64):
        (i,) = struct.unpack_from('<I', data, o)
        name = data[o + 4 : o + 52].split(b'\0')[0].decode()
        off, length = struct.unpack_from('<2I', data, o + 56)
        desc[i] = (name, base + off, length)
    return desc


def pp_modes(desc):
    # Sensor mode N: N-th streamConfiguration and the regSetting following it
    ids = sorted(desc)
    configs = [i for i in ids if desc[i][0] == 'streamConfiguration']
    settings = [i for i in ids if desc[i][0] == 'regSetting']
    return [(c, min(s for s in settings if s > c)) for c in configs]


def pp_regs(data, desc, setting):
    # {register address: offset of its value}
    _, off, length = desc[setting]
    result = {}
    for k in range(length // 40):
        entry = struct.unpack_from('<10I', data, off + 4 + k * 40)
        result[entry[1]] = desc[entry[3]][1]
    return result


def pp_resolution(data, desc, config):
    # Offset of the resolutionData record of the mode with this streamConfiguration
    _, off, length = next(d for d in desc.values() if d[0] == 'resolutionData')
    return data.index(struct.pack('<I', config), off, off + length) - 8


def pp_capabilities(desc):
    return [desc[i][1] for i in sorted(desc) if desc[i][0] == 'capability']

def blob_fixup_imx519_1080p60(ctx, file, file_path, *args, **kwargs):
    with open(file_path, 'rb') as f:
        data = bytearray(f.read())
    desc = pp_parse(data)
    modes = pp_modes(desc)

    # Mode 5 (4656x2618, 16:9 crop with the type 2 PDAF the AF tuning expects)
    # at 60 fps: PLL, CSI rate and readout timing of mode 0 (4656x3496@50)
    rec0 = pp_resolution(data, desc, modes[0][0])
    rec5 = pp_resolution(data, desc, modes[5][0])
    assert struct.unpack_from('<d', data, rec5 + 40) == (33.0,)
    regs0 = pp_regs(data, desc, modes[0][1])
    regs5 = pp_regs(data, desc, modes[5][1])
    for addr in (0x0303, 0x0307, 0x030B, 0x030D, 0x030E, 0x030F, 0x0820, 0x0821, 0x0822, 0x0823, 0x3C07, 0x3F78, 0x3F79):
        if addr in regs0 and addr in regs5:
            data[regs5[addr] : regs5[addr] + 4] = data[regs0[addr] : regs0[addr] + 4]
    llpck, fll0 = struct.unpack_from('<2I', data, rec0 + 12)
    fll = int(llpck * fll0 * 50.0 / (llpck * 60.0))
    struct.pack_into('<I', data, regs5[0x0340], fll >> 8)
    struct.pack_into('<I', data, regs5[0x0341], fll & 0xFF)
    struct.pack_into('<I', data, rec5 + 16, fll)  # frameLengthLines
    data[rec5 + 28 : rec5 + 32] = data[rec0 + 28 : rec0 + 32]  # outputPixelClock
    struct.pack_into('<d', data, rec5 + 40, 60.0)  # frameRate

    with open(file_path, 'wb') as f:
        f.write(data)


lib_fixups: lib_fixups_user_type = {
    **lib_fixups,
    (
        'com.qualcomm.qti.ant@1.0.so',
        'com.qualcomm.qti.dpm.api@1.0',
        'com.qualcomm.qti.imscmservice@1.0',
        'com.qualcomm.qti.imscmservice@2.0',
        'com.qualcomm.qti.imscmservice@2.1',
        'com.qualcomm.qti.imscmservice@2.2',
        'com.qualcomm.qti.uceservice@2.0',
        'com.qualcomm.qti.uceservice@2.1',
        'libmmosal',
        'vendor.qti.hardware.data.cne.internal.api@1.0',
        'vendor.qti.hardware.data.cne.internal.constants@1.0',
        'vendor.qti.hardware.data.cne.internal.server@1.0',
        'vendor.qti.hardware.data.connection@1.0',
        'vendor.qti.hardware.data.connection@1.1',
        'vendor.qti.hardware.data.dynamicdds@1.0',
        'vendor.qti.hardware.data.iwlan@1.0',
        'vendor.qti.hardware.data.qmi@1.0',
        'vendor.qti.hardware.qteeconnector@1.0',
        'vendor.qti.hardware.radio.ims@1.0',
        'vendor.qti.hardware.radio.ims@1.1',
        'vendor.qti.hardware.radio.ims@1.2',
        'vendor.qti.hardware.radio.ims@1.3',
        'vendor.qti.hardware.radio.ims@1.4',
        'vendor.qti.hardware.wifidisplaysession@1.0',
        'vendor.qti.ims.callinfo@1.0',
        'vendor.qti.ims.rcsconfig@1.0',
        'vendor.qti.imsrtpservice@2.0.so',
        'vendor.qti.imsrtpservice@2.1.so',
    ): lib_fixup_vendor_suffix,
    'libdisplayconfig.qti': lib_fixup_system_ext_suffix,
}

blob_fixups: blob_fixups_user_type = {
    'odm/bin/hw/vendor.oplus.hardware.biometrics.face@1.0-service': blob_fixup()
        .binary_regex_replace(
            b'/odm/vendor/firmware/megviifacepp_model_tee',
            b'/mnt/vendor/opporeserve/face_model_tee'.ljust(43, b'\x00'),
        ),
    'odm/lib64/libcalib_param_parser.so': blob_fixup()
        .binary_regex_replace(rb'libstdc\+\+\.so\x00', b'libc.so\x00\x00\x00\x00\x00\x00'),
    'system_ext/lib64/libantradio.so': blob_fixup()
        .add_needed('libnativehelper_shim.so'),
    'system_ext/lib64/lib-imsvideocodec.so': blob_fixup()
        .add_needed('libgui_shim.so'),
    'system_ext/priv-app/seccamservice/seccamservice.apk': blob_fixup()
        .apktool_patch('blob-patches/seccamservice/'),
    'vendor/bin/cnss-daemon': blob_fixup()
        .sig_replace(
            '20 00 80 52 61 0A 80 52 C2 00 80 52',  # mov w0,#1; mov w1,#0x53; mov w2,#6
            '20 00 80 52 A1 09 80 52 C2 00 80 52',  # mov w0,#1; mov w1,#0x4d; mov w2,#6
        ),
    'vendor/etc/sensors/hals.conf': blob_fixup()
        .regex_replace('oplus.sensors.ssc.so', ''),
    'vendor/lib64/libvidhance.so': blob_fixup()
        .add_needed('libcomparetf2_shim.so'),
    ('vendor/lib64/libwvhidl.so', 'vendor/lib64/mediadrm/libwvdrmengine.so'): blob_fixup()
        .add_needed('libcrypto_shim.so'),
    'vendor/lib64/sensors.ssc.so': blob_fixup()
        .binary_regex_replace(b'qti.sensor.proximity_fake', b'android.sensor.proximity\x00')
        .binary_regex_replace(b'\xA9\xC7\x84\x52\x49\\?\xA0\x72', b'\x09\x01\x80\x52\x1F\x20\x03\xD5'),
    'vendor/lib64/camera/com.qti.sensormodule.sunny_imx519.bin': blob_fixup()
        .call(blob_fixup_imx519_1080p60, need_tmp_dir=False),
    'vendor/lib64/hw/camera.qcom.so': blob_fixup()
        # IPENode::UpdateClock: budget the IPE clock for 60 fps, there are no session parameters
        .sig_replace('A8 83 1F F8 08 68 69 B8 28 02 00 34',
                     'A8 83 1F F8 88 07 80 52 28 02 00 34'),
    'vendor/lib64/hw/com.qti.chi.override.so': blob_fixup()
        # FindBestSensorMode: also take the 60 fps 16:9 mode 5 for 4:3 configs up to 2560 wide
        # (video next to a 4:3 preview), full size 4:3 photo configs keep mode 4
        .sig_replace('08 C5 02 71 CB 00 00 54 01 00 00 14 E8 07 41 F9 08 A1 05 91 E8 BF 00 F9 05 00 00 14 E8 07 41 F9 08 81 04 91 E8 BF 00 F9 01 00 00 14',
                     'E9 C7 40 F9 29 01 40 B9 0A 2D 80 52 0B 24 80 52 3F 01 28 71 4B 91 8B 9A 1F C5 02 71 4B A1 8B 9A E8 07 41 F9 08 01 0B 8B E8 BF 00 F9'),
}  # fmt: skip

module = ExtractUtilsModule(
    'findx',
    'oppo',
    blob_fixups=blob_fixups,
    lib_fixups=lib_fixups,
    namespace_imports=namespace_imports,
)

if __name__ == '__main__':
    utils = ExtractUtils.device(module)
    utils.run()
