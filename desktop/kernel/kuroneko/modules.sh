#!/usr/bin/env bash
set -eu
here=$(cd "$(dirname "$0")" && pwd)
cd "$WORK/garden"
export ARCH=arm64 CROSS_COMPILE=aarch64-linux-gnu- PATH=/tool/usr/bin:$PATH LD_LIBRARY_PATH=/tool/usr/lib/x86_64-linux-gnu
root=$WORK/vendor/mediatek/kernel_modules
# Android Q ABI and WMT are retained. Apply only the reviewed gen4m RX backport.
rx_patch="$here/wlan-rx.patch"
echo "29b32c86250e9fc27082b61c871da8a8a4eda9a9c43ae0c6844532dbb4412a6e  $rx_patch" | sha256sum -c
patch --batch --forward --fuzz=0 -p1 -d "$root/connectivity/wlan/core/gen4m" < "$rx_patch"
sym=""
for m in connectivity/common connectivity/bt/mt66xx/legacy connectivity/gps connectivity/fmradio connectivity/wlan/adaptor connectivity/wlan/core/gen4m fpsgo_cus met_drv/4.9; do
    flags=()
    case $m in
        */gen4m) flags=(DRIVER_BUILD_DATE=20261218000000 CONFIG_MTK_COMBO_WIFI_HIF=axi MODULE_NAME=wlan_drv_gen4m MTK_COMBO_CHIP=CONNAC WLAN_CHIP_ID=6765 MTK_ANDROID_WMT=y) ;;
        */fmradio) flags=(CONFIG_FM_USER_LOAD=1 CFG_FM_CHIP_ID=6631) ;;
    esac
    log=$WORK/mod-${m##*/}.log
    make -j8 O="$WORK/out" M="$root/$m" CC="$CLANG" HOSTCFLAGS="-O2 -fcommon" CLANG_TRIPLE=aarch64-linux-gnu- MTK_PLATFORM=mt6765 TARGET_BUILD_VARIANT=user MTK_CONSYS_ADIE=MT6631 AUTOCONF_H="$WORK/out/include/generated/autoconf.h" TOP="$WORK" KBUILD_EXTRA_SYMBOLS="$sym" "${flags[@]}" modules >"$log" 2>&1 || { tail -40 "$log"; exit 1; }
    echo "$m built"
    case $m in
        */common|*/adaptor) sym="$sym $root/$m/Module.symvers" ;;
    esac
done

mkdir -p "$WORK/result/modules" "$WORK/result/compact"
find "$root" -name '*.ko' -exec cp {} "$WORK/result/modules/" \;
for m in "$WORK"/result/modules/*.ko; do
    aarch64-linux-gnu-strip --strip-debug -o "$WORK/result/compact/$(basename "$m")" "$m"
done
test "$(find "$WORK/result/modules" -name '*.ko' | wc -l)" = 8