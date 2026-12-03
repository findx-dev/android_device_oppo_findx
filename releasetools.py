# Copyright (C) 2009 The Android Open Source Project
# Copyright (c) 2011, The Linux Foundation. All rights reserved.
# Copyright (C) 2017-2022 The LineageOS Project
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import common
import re

def FullOTA_InstallBegin(info):
  AddFaceModelCopy(info)
  return

def FullOTA_InstallEnd(info):
  OTA_InstallEnd(info)
  return

def IncrementalOTA_InstallEnd(info):
  OTA_InstallEnd(info)
  return

def FullOTA_Assertions(info):
  AddTrustZoneAssertion(info, info.input_zip)
  return

def IncrementalOTA_Assertions(info):
  AddTrustZoneAssertion(info, info.target_zip)
  return

def AddImage(info, basename, dest):
  path = "IMAGES/" + basename
  if path not in info.input_zip.namelist():
    return

  data = info.input_zip.read(path)
  common.ZipWriteStr(info.output_zip, basename, data)
  info.script.Print("Patching {} image unconditionally...".format(dest.split('/')[-1]))
  info.script.AppendExtra('package_extract_file("%s", "%s");' % (basename, dest))

def OTA_InstallEnd(info):
  AddImage(info, "dtbo.img", "/dev/block/bootdevice/by-name/dtbo")
  AddImage(info, "vbmeta.img", "/dev/block/bootdevice/by-name/vbmeta")
  return

def AddTrustZoneAssertion(info, input_zip):
  android_info = info.input_zip.read("OTA/android-info.txt")
  m = re.search(r'require\s+version-trustzone\s*=\s*(\S+)', android_info.decode('utf-8'))
  if m:
    versions = m.group(1).split('|')
    if len(versions) and '*' not in versions:
      cmd = 'assert(xiaomi.verify_trustzone(' + ','.join(['"%s"' % tz for tz in versions]) + ') == "1" || abort("ERROR: This package requires firmware from an Android 10 based MIUI build. Please upgrade firmware and retry!"););'
      info.script.AppendExtra(cmd)
  return

# Copy face recognition model from stock odm partition to opporeserve2.
FACE_MODEL_SCRIPT = '''#!/system/bin/sh

MODEL_SHA1=8a5af2e5aa36d56d698bc39a3ed7d60036bf9649
STOCK_MODEL=vendor/firmware/megviifacepp_model_tee
MODEL=face_model_tee

BLOCK=/dev/block/bootdevice/by-name
TMP=/tmp/face_model
RESERVE=$TMP/opporeserve

sha1() {
    sha1sum "$1" 2>/dev/null | cut -d " " -f 1
}

# Copies the model from an ODM tree mounted at $1 if it is the expected one.
copy_from() {
    [ "$(sha1 $1/$STOCK_MODEL)" = "$MODEL_SHA1" ] || return 1
    cp $1/$STOCK_MODEL $RESERVE/$MODEL.tmp &&
        chmod 0644 $RESERVE/$MODEL.tmp &&
        mv $RESERVE/$MODEL.tmp $RESERVE/$MODEL &&
        echo "face_model: copied from $2"
}

mkdir -p $RESERVE $TMP/odm $TMP/vendor $TMP/euclid
if ! mount -t ext4 $BLOCK/opporeserve2 $RESERVE; then
    echo "face_model: cannot mount opporeserve2"
    exit 1
fi

if [ "$(sha1 $RESERVE/$MODEL)" != "$MODEL_SHA1" ]; then
    # Plain ODM partition.
    if mount -o ro $BLOCK/odm $TMP/odm; then
        copy_from $TMP/odm "the odm partition"
        umount $TMP/odm
    fi
    # ColorOS loop mounts its ODM from /vendor/euclid/odm.img instead.
    if [ "$(sha1 $RESERVE/$MODEL)" != "$MODEL_SHA1" ] && mount -o ro $BLOCK/vendor $TMP/vendor; then
        if [ -f $TMP/vendor/euclid/odm.img ] &&
                mount -t ext4 -o ro,loop $TMP/vendor/euclid/odm.img $TMP/euclid; then
            copy_from $TMP/euclid "the ColorOS euclid odm image"
            umount $TMP/euclid
        fi
        umount $TMP/vendor
    fi
fi

rm -f $RESERVE/$MODEL.tmp
[ "$(sha1 $RESERVE/$MODEL)" = "$MODEL_SHA1" ]
status=$?

sync
umount $RESERVE
rm -rf $TMP
exit $status
'''

def AddFaceModelCopy(info):
  # Runs before the ODM partition is written, while it may still be stock.
  common.ZipWriteStr(info.output_zip, "face_model.sh", FACE_MODEL_SCRIPT)
  info.script.AppendExtra('package_extract_file("face_model.sh", "/tmp/face_model.sh");')
  info.script.AppendExtra('set_metadata("/tmp/face_model.sh", "uid", 0, "gid", 0, "mode", 0755);')
  info.script.AppendExtra('run_program("/tmp/face_model.sh") == 0 || abort("E3001: The face unlock model was not found. '
                          'Install the latest stock ColorOS before installing LineageOS.");')
  info.script.AppendExtra('delete("/tmp/face_model.sh");')
  return
