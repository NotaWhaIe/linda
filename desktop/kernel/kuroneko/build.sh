#!/usr/bin/env bash
# Linux lab only. No device connection, ramdisk changes, or flashing.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${LAB:?Absolute path to the local KernelLab input directory}"
: "${WORK:?New absolute path on a case-sensitive filesystem}"
: "${CLANG:?Absolute path to clang r353983c}"
: "${PY2:?Absolute path to python2.7 for MediaTek DrvGen}"
[[ "$WORK" = /* && ! -e "$WORK" && "$LAB" = /* && "$WORK" != *" "* ]]
export WORK CLANG PY2 ARCH=arm64 CROSS_COMPILE=aarch64-linux-gnu-
cd "$LAB"
sha256sum -c <<'HASH'
7dbd03141282abc47d461374bba399a7b6c196a2a310a29aaa8401a8447fe017  garden.tgz
8af1e3e8a5183c46929f21bfacee67317fb4ca307b48aa2ba3495505ebfb8173  dandelion.tar.gz
dd3269d00b68c9a0b3dc3a5bca1f029b3c2c41489719ac56e269606fe58b3011  mtk-modules.tar.gz
d7248e0caa98ec3527206beb7d1753d3aeba1890dbd2ffc10a6e6847006d4731  stock.dtb
371f5fdfb05eb0bee2c05f1fe9e9a574475ff1d26a9f6f749cfe3dcebf1e9dd2  stock-overlay-0.dtbo
HASH
mkdir -p "$WORK"/{garden,micode,out,result/objects,vendor/mediatek/kernel_modules}
tar xzf garden.tgz --strip-components=1 -C "$WORK/garden"
tar xzf dandelion.tar.gz --strip-components=1 -C "$WORK/micode"
tar xzf mtk-modules.tar.gz --strip-components=1 -C "$WORK/vendor/mediatek/kernel_modules"
cd "$WORK/garden"
printf '\n' >> Kconfig
patch --batch --fuzz=0 -p1 < "$here/../angelican-usb.patch"
patch --batch --fuzz=0 -p1 < "$here/hardware.patch"
patch --batch --fuzz=0 -p1 < "$here/qmu.patch"
patch --batch --fuzz=0 -p1 < "$here/pio.patch"
case "${LINDA_FDT_COPY:-disabled}" in
    disabled) ;;
    enabled) patch --batch --fuzz=0 -p1 < "$here/fdt-copy.patch" ;;
    *) echo "Invalid LINDA_FDT_COPY" >&2; exit 64 ;;
esac
case "${LINDA_WINUSB:-disabled}" in
    disabled) ;;
    private-test)
        gcc -Wall -Wextra -Werror -O2 -fsanitize=address,undefined -no-pie \
            "$here/test_winusb.c" -o "$WORK/winusb-test"
        "$WORK/winusb-test"
        cp "$here/linda_winusb.h" drivers/usb/gadget/
        patch --batch --fuzz=0 -p1 < "$here/winusb.patch"
        ;;
    *) exit 64 ;;
esac
patch --batch --fuzz=0 -p1 < "$here/usb-lifetime.patch"
patch --batch --fuzz=0 -p1 < "$here/pcm-retire.patch"
patch --batch --fuzz=0 -p1 < "$here/uac2-packet.patch"
p=drivers/misc/mediatek/base/power
cp -a "$WORK/micode/$p/cpufreq_v1/." "$p/cpufreq_v1/"
cp "$WORK/micode/$p/mt6765/"mtk_{gpufreq_core,gpu_bw}.{c,h} "$p/mt6765/"
p=drivers/misc/mediatek/gpu/ged/src
cp "$WORK/micode/$p/"ged_{hal,dvfs}.c "$p/"
cp "$here/angelican.config" "$WORK/out/.config"
scripts/config --file "$WORK/out/.config" --disable MTK_MUSB_QMU_SUPPORT \
    --disable MTK_MUSB_QMU_PURE_ZLP_SUPPORT --disable MTK_UAC_POWER_SAVING
python3 "$here/../test_android_guard.py"
python3 "$here/test_streams.py"
python3 "$here/test_usb_overlap.py"
python3 "$here/test_usb_lifetime.py"
python3 "$here/test_pcm_retire.py"
python3 "$here/test_uac2_packet.py"
python3 "$here/test_camera_binding.py"
if [[ ${CHECK_ONLY:-0} == 1 ]]; then exit 0; fi
build() {
    make O="$WORK/out" -j"${JOBS:-8}" HOSTCFLAGS="-O2 -fcommon" \
      CC="$CLANG" CLANG_TRIPLE=aarch64-linux-gnu- python="$PY2" "$@"
}
build olddefconfig
grep -qx '# CONFIG_MTK_MUSB_QMU_SUPPORT is not set' "$WORK/out/.config"
build Image.gz-dtb
bash "$here/modules.sh"
out="$WORK/out"
dst="$WORK/result"
cp "$out"/{Module.symvers,.config,System.map,arch/arm64/boot/Image.gz} "$dst/"
cp "$out"/drivers/usb/gadget/function/usb_f_u{vc,ac2}.o "$dst/objects/"
cp "$LAB"/{stock.dtb,stock-overlay-0.dtbo} "$WORK/"
cp -a "$LAB/vendor-modules" "$WORK/"
scripts/dtc/ufdt_apply_overlay "$WORK/stock.dtb" "$WORK/stock-overlay-0.dtbo" "$dst/verified-merged.dtb"
cat "$dst/Image.gz" "$WORK/stock.dtb" > "$dst/Image.gz-dtb.lab"
cd "$dst"
python3 "$here/audit.py"
