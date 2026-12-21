#!/bin/bash
# Argument: fresh WORK directory printed by check_boot_linux.sh.
set -euo pipefail
test -n "$1"
src=$(cd "$(dirname "$0")" && pwd)/phone/test_early_boot.c
cd "$1/phone"
cross=/crossdev/usr/aarch64-linux-gnu
test -s bundle.h
gcc -I. -O2 -Wall -Wextra -Werror -fsanitize=address,undefined -no-pie "$src" -o simulate
./simulate
aarch64-linux-gnu-gcc -I. -O2 -Wall -Wextra -Werror -isystem "$cross/include" -B"$cross/lib/" -static "$src" -o arm-sim
LD_LIBRARY_PATH=/crossdev/usr/lib/x86_64-linux-gnu /crossdev/usr/bin/qemu-aarch64 ./arm-sim
