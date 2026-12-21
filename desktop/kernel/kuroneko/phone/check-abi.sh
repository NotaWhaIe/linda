#!/bin/bash
set -eu
src=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
sed -n '/^#include <linux\/ioctl.h>/,/^#define UVCIOC_SEND_RESPONSE/p' "$WORK/garden/drivers/usb/gadget/function/uvc.h" >vendor_uvc.h
for mode in new old; do
    flags=()
    if [ "$mode" = old ]; then flags=(-DLEGACY -I. -isystem "$UAPI/include"); fi
    aarch64-linux-gnu-gcc "${flags[@]}" -isystem "$CROSSDEV/include" -c "$src/abi.c" -o "$mode.o"
    aarch64-linux-gnu-objcopy -j .rodata -O binary "$mode.o" "$mode.bin"
done
test -s old.bin
cmp new.bin old.bin
echo "ARM64 UAPI: $(($(stat -c %s old.bin)/8)) ioctl, layout and constant checks passed"
