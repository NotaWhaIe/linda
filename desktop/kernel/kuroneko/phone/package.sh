#!/bin/bash
# Linux only. Creates an overlay fragment, never a boot image.
set -euo pipefail
mode=${LINDA_USB_IDS:-disabled}
case "$mode" in
    disabled) output=phone ;;
    private-test) output=phone-private-test ;;
    *) echo "Invalid LINDA_USB_IDS" >&2; exit 64 ;;
esac
src=$(cd "$(dirname "$0")" && pwd)
: "${WORK:?kernel build directory}" "${VENDOR:?extracted factory vendor/lib/modules}" "${CROSSDEV:?cross sysroot}"
[[ "$WORK" = /* && ! -e "$WORK/$output" && ! -L "$WORK/$output" ]] || exit 65
cd "$WORK/result"
python3 "$src/../audit.py"
cmp "$WORK/out/arch/arm64/boot/Image.gz" Image.gz
grep -qx '# CONFIG_MTK_MUSB_QMU_SUPPORT is not set' .config
grep -q ' host_capture$' System.map
strings objects/usb_f_uac2.o | grep -x 'usb_f_uac2.host_capture' >/dev/null
diff -qr "$VENDOR" ../vendor-modules
mkdir "$WORK/$output"
cd "$WORK/$output"
mkdir -p overlay.d/sbin
bin=$PWD/overlay.d/sbin
{
    grep '^#define UTS_VERSION ' ../out/include/generated/compile.h | sed s/UTS_VERSION/EXPECTED_VERSION/
    echo '#define EXPECTED_RELEASE "4.9.190-perf-lindalab"'
    for f in ../result/compact/*.ko; do
        name=$(basename "$f" .ko)
        echo "extern const unsigned char start_$name[],end_$name[];"
        echo "__asm__(\".pushsection .rodata\\nstart_$name:\\n.incbin \\\"$f\\\"\\nend_$name:\\n.popsection\");"
    done
    echo 'static const struct {const char *name,*id; long size; const unsigned char *start,*end; const char *stock_hash,*new_hash;} mods[]={'
    for f in ../result/compact/*.ko; do
        name=$(basename "$f" .ko)
        stock_hash=$(sha256sum "$VENDOR/$name.ko" | cut -d' ' -f1)
        new_hash=$(sha256sum "$f" | cut -d' ' -f1)
        echo "{\"$name.ko\",\"$name\",$(stat -c %s "$VENDOR/$name.ko"),start_$name,end_$name,\"$stock_hash\",\"$new_hash\"},"
    done
    echo '};'
} > bundle.h
flags=(-I. -O2 -Wall -Wextra -Werror)
for f in early uvc; do
    gcc "${flags[@]}" -fsanitize=address,undefined -no-pie -DTEST "$src/$f.c" -o "$f-test"
    aarch64-linux-gnu-gcc "${flags[@]}" -isystem "$CROSSDEV/include" -B"$CROSSDEV/lib/" -static -s "$src/$f.c" -o "$bin/linda-$f"
done
gcc "${flags[@]}" -fsanitize=address,undefined -no-pie "$src/mock.c" -o mock-test
./mock-test
gcc "${flags[@]}" -DTEST "$src/guardian.c" -o guardian-test
python3 "$src/test_profile.py" ./guardian-test
if [ -n "${MKSH:-}" ]; then
    gcc "${flags[@]}" -DTEST "-DSHELL=\"$MKSH\"" "$src/guardian.c" -o guardian-mk
    LAB_SHELL="$MKSH" python3 "$src/test_profile.py" ./guardian-mk
fi
aarch64-linux-gnu-gcc "${flags[@]}" -isystem "$CROSSDEV/include" -B"$CROSSDEV/lib/" -static -s "$src/guardian.c" -o "$bin/linda-guardian"
if [ -n "${QEMU:-}" ]; then
    aarch64-linux-gnu-gcc "${flags[@]}" -isystem "$CROSSDEV/include" -B"$CROSSDEV/lib/" -static "$src/mock.c" -o mock-arm64
    "$QEMU" ./mock-arm64
fi
if [ -n "${UAPI:-}" ]; then bash "$src/check-abi.sh"; fi
mkdir -p incomplete
mkdir altered altered-stock
cp "$VENDOR"/*.ko altered-stock/
printf X | dd of=altered-stock/wmt_drv.ko bs=1 count=1 conv=notrunc status=none
cp ../result/compact/*.ko altered/
printf 'X' | dd of=altered/fpsgo.ko bs=1 count=1 conv=notrunc status=none
./early-test "$VENDOR" ../result/compact incomplete altered altered-stock
./uvc-test
printf '%s\n' 'on post-fs' '    exec u:r:magisk:s0 0 0 -- ${MAGISKTMP}/linda-early' > overlay.d/linda.rc
install -m 0644 "$src/profile.sh" "$bin/linda-profile"
if [ "$mode" = private-test ]; then
    # Non-unique pid.codes test IDs. Never distribute, sell or manufacture.
    test "$(id -u)" = 0
    printf '%s\n' 'PRIVATE TEST ONLY. Non-unique USB IDs. Never distribute, sell or manufacture.' > PRIVATE-TEST.txt
    printf '%s\n' '0x1209 0x0001 0x0002' > "$bin/linda-ids"
    chmod 0444 "$bin/linda-ids"
    test "$(stat -c '%u:%a' "$bin/linda-ids")" = 0:444
else
    test ! -e "$bin/linda-ids"
fi
file "$bin"/*
sha256sum overlay.d/linda.rc overlay.d/sbin/* ../result/Image.gz-dtb.lab > SHA256SUMS
