#!/bin/bash
# Linux lab only. No mount, module load, device or live profile.
set -euo pipefail
export LC_ALL=C PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=/lab/pythonlib UAPI=/uapi49
export CROSSDEV=/crossdev/usr/aarch64-linux-gnu VENDOR=/inspect49/modules
export QEMU=/crossdev/usr/bin/qemu-aarch64 LD_LIBRARY_PATH=/crossdev/usr/lib/x86_64-linux-gnu MKSH=/crossdev/bin/mksh
export PATCHVBMETAFLAG=false
lab=$(cd "$(dirname "$0")" && pwd)
src=$lab/src/kuroneko
bundle=/lab/Kuroneko-critic-20261217/WinUSB
export WORK=$(mktemp -d /tmp/linda-boot.XXXXXXXX)
cd "$WORK"
echo "$WORK"
echo "d7e69a2891a5a1ee3151347403e6d0e21bb097864363d48d366bdfefd931b052  $lab/magiskboot.x64" | sha256sum -c
install -m755 "$lab/magiskboot.x64" mb
for name in garden result out vendor-modules stock.dtb stock-overlay-0.dtbo; do
    ln -s "/critic53/$name" .
done
cmp result/Image.gz-dtb.lab "$bundle/Image.gz-dtb.lab"
cmp result/.config "$bundle/kernel.config"
cmp result/Module.symvers "$bundle/Module.symvers"
garden/scripts/dtc/ufdt_apply_overlay stock.dtb stock-overlay-0.dtbo merged.dtb
cmp merged.dtb "$bundle/verified-merged.dtb"
cmp "$src/linda_winusb.h" garden/drivers/usb/gadget/linda_winusb.h
gcc -Wall -Wextra -Werror -O2 -fsanitize=address,undefined -no-pie "$src/test_winusb.c" -o winusb
./winusb
for mode in disabled private-test; do
    label=phone
    image=$lab/images/boot.img
    if [[ $mode == private-test ]]; then label=phone-private-test; image=$lab/images/boot-private-test.img; fi
    LINDA_USB_IDS=$mode bash "$src/phone/package.sh"
    mkdir "$mode"
    (
        cd "$mode"
        mb=$WORK/mb
        "$mb" unpack -n "$image"
        cmp kernel ../result/Image.gz
        cmp kernel_dtb ../stock.dtb
        tail -c +65 dtb | cmp - kernel_dtb
        "$mb" repack -n "$image" rebuilt.img
        cmp "$image" rebuilt.img
        "$mb" decompress ramdisk.cpio raw
        sha256sum raw kernel kernel_dtb dtb rebuilt.img
        rc=0
        "$mb" cpio raw test || rc=$?
        test "$rc" = 1
        "$mb" cpio raw 'ls -r'
        mkdir unpacked
        (cd unpacked; "$mb" cpio ../raw extract)
        for f in ../"$label"/overlay.d/linda.rc ../"$label"/overlay.d/sbin/*; do
            dest=unpacked/$(realpath --relative-to="../$label" "$f")
            cmp "$f" "$dest"
            test "$(stat -c '%u:%g:%a' "$f")" = "$(stat -c '%u:%g:%a' "$dest")"
        done
        (cd unpacked/overlay.d/sbin
         rc=0; "$QEMU" ./linda-guardian ids || rc=$?
         if [[ $mode == private-test ]]; then test "$rc" = 0; else test "$rc" = 3; fi
         echo "$mode ARM64 guardian ids rc=$rc")
        cp raw restored
        "$mb" cpio restored restore
        "$mb" cpio restored test
        mkdir stock
        (cd stock; "$mb" cpio ../restored extract; test ! -e overlay.d; test ! -e .backup)
        sha256sum restored stock/init
    )
done
diff -qr disabled/stock private-test/stock
cmp disabled/restored private-test/restored
echo 'Both independent round trips, ARM64 binaries, guardian ID gates and ramdisk restores passed'
