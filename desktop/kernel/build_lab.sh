#!/usr/bin/env bash
# Offline only. Run at the root of a disposable, unmodified Linux source tree.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${OUT:?Set OUT to a new absolute Linux build directory}"
: "${RUNNING_CONFIG:?Provide the uncompressed Redmi kernel config}"
: "${CLANG:?Set CLANG to the r353983c clang binary}"
[[ "$OUT" = /* && ! -e "$OUT" && -f arch/arm64/configs/angelican_defconfig ]]
grep -q 'CONFIG_ARCH_MTK_PROJECT="angelican"' "$RUNNING_CONFIG"
mkdir -p "$OUT"
# This fork ends its Kconfig on a source directive without a newline.
if [[ $(tail -c 1 Kconfig | wc -l) == 0 ]]; then
    printf '\n' >> Kconfig
fi
patch --batch --fuzz=0 --dry-run -p1 < "$here/angelican-usb.patch"
patch --batch --fuzz=0 -p1 < "$here/angelican-usb.patch"
python3 "$here/test_android_guard.py"
export ARCH=arm64 CROSS_COMPILE=aarch64-linux-gnu-
build() {
    make -j"${JOBS:-4}" O="$OUT" HOSTCFLAGS="-O2 -fcommon" CC="$CLANG" \
        CLANG_TRIPLE=aarch64-linux-gnu- "$@"
}
sed 's/\r$//' "$RUNNING_CONFIG" > "$OUT/.config"
scripts/config --file "$OUT/.config" -d KURONEKO -e MEDIA_SUPPORT -e MEDIA_CAMERA_SUPPORT \
    -e VIDEO_DEV -e USB_CONFIGFS_F_UVC -e USB_CONFIGFS_F_UAC2
build olddefconfig
for key in VIDEO_V4L2 USB_F_UVC USB_F_UAC2 USB_CONFIGFS_F_FS; do
    grep -qx "CONFIG_${key}=y" "$OUT/.config"
done
build drivers/usb/gadget/
# Compare these kernel providers against stock. No module version substitution.
cp "$OUT/drivers/usb/gadget/libcomposite.o" "$OUT/libcomposite.o"
cp "$OUT/drivers/usb/gadget/udc/core.o" "$OUT/udc.o"
# Build consumers separately. The in-tree booleans force built-in drivers,
# so use explicit Kbuild targets for this dependency audit only.
base=$OUT
OUT=$base/consumers
mkdir -p "$OUT" "$base/obj"
sed 's/\r$//' "$RUNNING_CONFIG" > "$OUT/.config"
scripts/config --file "$OUT/.config" -d KURONEKO -m MEDIA_SUPPORT -e MEDIA_CAMERA_SUPPORT -m VIDEO_DEV
build olddefconfig
build CONFIG_USB_F_UVC=m CONFIG_USB_F_UAC2=m CONFIG_VIDEOBUF2_CORE=m \
    CONFIG_VIDEOBUF2_MEMOPS=m CONFIG_VIDEOBUF2_VMALLOC=m CONFIG_FRAME_VECTOR=m \
    drivers/usb/gadget/ drivers/media/v4l2-core/ mm/frame_vector.o
cp "$OUT"/drivers/usb/gadget/function/usb_f_u{vc,ac2}.o "$OUT/mm/frame_vector.o" "$base/obj"
cp "$OUT"/drivers/media/v4l2-core/{videodev,v4l2-common,videobuf2-core,videobuf2-v4l2,videobuf2-memops,videobuf2-vmalloc}.o "$base/obj"
echo "USB object build only. This is not a boot image."
