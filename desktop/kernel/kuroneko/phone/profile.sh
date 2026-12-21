#!/system/bin/sh
# Called only by the boot-local guardian, with its own directory as cwd.
# No other gadget, no persistent property, no unconditional unlink of MIUI links.
set -eu
PATH=/system/bin:/system/xbin
g=/config/usb_gadget/g1
bus=/sys/class/udc/musb-hdrc
c=$g/configs/b.1
v=$g/functions/uvc.linda
a=$g/functions/uac2.linda
f=$v/streaming/uncompressed/yuyv/qvga
adb=$g/functions/ffs.adb
[ "$(uname -r)" = 4.9.190-perf-lindalab ] || exit 2
[ "$(getprop ro.product.device)" = angelican ] || exit 2
[ "$(getprop ro.build.version.incremental)" = V12.0.14.0.QCSRUXM ] || exit 2
[ "$(getprop sys.usb.configfs)" = 1 ] || exit 2
[ "$(getprop vendor.usb.controller)" = musb-hdrc ] || exit 2
[ -d "$c" ] && [ -f "$g/UDC" ] || exit 2
# Non-unique pid.codes private tests ONLY. Do not distribute, sell or manufacture.
# https://pid.codes/1209/0001/ and https://pid.codes/1209/0002/
# Pin both layouts. Reject extra lines, reversed IDs, stock Xiaomi IDs and BOMs.
vid=0x1209
pid=0x0001
companion=0x0002
case "$1" in probe|start) ./linda-guardian ids || exit 3;; esac
old=$2
case "$old" in adb|none) ;; *) exit 4;; esac
target=linda
mode=${3:-normal}
case "$mode" in
    normal) if [ "$old" = adb ]; then target=linda,adb; pid=$companion; fi;;
    local-video|local-call) : ;; # no ffs.adb, even if the original profile was adb
    *) exit 4;;
esac
eqfile() { actual=$(cat "$1") && [ "$actual" = "$2" ]; }
prop() { actual=$(getprop "$1") && [ "$actual" = "$2" ]; }
config() { prop sys.usb.config "$1"; }
state() { prop sys.usb.state "$1"; }
points() { dest=$(readlink -f "$1") && [ "$dest" = "$2" ] && [ -L "$1" ]; }
bare() { eqfile "$g/UDC" ''; }
vacant() {
    bare || return 1
    for entry in "$c"/*; do if [ -L "$entry" ]; then return 1; fi; done
    return 0
}
local_debug() {
    for name in service.adb.tcp.port persist.adb.tcp.port; do
        port=$(getprop "$name") || return 1
        case "$port" in ''|0|-1) ;; *) return 1;; esac
    done
    prop ro.adb.secure 1
}
debug_allowed() {
    # A transient none during a USB reset must never authorize a guest session.
    prop persist.sys.usb.config "$old"
}
serial_ready() { prop sys.usb.ffs.ready 1 && prop init.svc.adbd running; }
defaults() {
    eqfile "$g/idVendor" 0x2717 && eqfile "$g/idProduct" 0xff08 &&
    eqfile "$g/bDeviceClass" 0x00 && eqfile "$g/bDeviceSubClass" 0x00 &&
    eqfile "$g/bDeviceProtocol" 0x00
}
original() {
    config "$old" && state "$old" && defaults || return 1
    if [ "$old" = none ]; then vacant && prop init.svc.adbd stopped; return; fi
    serial_ready && eqfile "$g/UDC" musb-hdrc && points "$c/f1" "$adb" || return 1
    for p in "$c"/*; do if [ -L "$p" ] && [ "$p" != "$c/f1" ]; then return 1; fi; done
    return 0
}
clean() {
    for fn in "$g"/functions/uvc.* "$g"/functions/uac2.*; do
        if [ -e "$fn" ]; then return 1; fi
    done
    return 0
}
preflight() {
    [ "$(getenforce)" = Enforcing ] && original && clean && debug_allowed && local_debug && prop vendor.usb.acm_enable 0 && prop vendor.usb.acm_cnt 0 &&
    eqfile "$g/os_desc/use" 0 && [ -x ./linda-uvc ] && [ -d "$bus" ]
}
wait_for() {
    i=0
    until "$@"; do
        i=$((i+1)); [ "$i" -lt 40 ] || return 1
        sleep 0.1
    done
}
released() { config none && state none && vacant && prop init.svc.adbd stopped && prop sys.usb.ffs.ready 0; }
owned() {
    config "$target" || return 1
    for p in "$c"/*; do
        [ -L "$p" ] || continue
        case "$p" in
            "$c/f1") points "$p" "$v" || return 1;;
            "$c/f2") points "$p" "$a" || return 1;;
            "$c/f3") [ "$target" = linda,adb ] && points "$p" "$adb" || return 1;;
            *) return 1;;
        esac
    done
    return 0
}
layout() {
    owned && points "$c/f1" "$v" && points "$c/f2" "$a" &&
    eqfile "$g/idVendor" "$vid" && eqfile "$g/idProduct" "$pid" &&
    eqfile "$g/bDeviceClass" 0xef && eqfile "$g/bDeviceSubClass" 0x02 &&
    eqfile "$g/bDeviceProtocol" 0x01 || return 1
    if [ "$target" = linda,adb ]; then points "$c/f3" "$adb"; else [ ! -L "$c/f3" ]; fi
}
complete() {
    [ "$(getenforce)" = Enforcing ] && layout && debug_allowed && local_debug && eqfile "$g/os_desc/use" 0 || return 1
    if [ "$target" = linda,adb ]; then serial_ready; else prop init.svc.adbd stopped && prop sys.usb.ffs.ready 0; fi
}
guard() { config "$target" && bare || exit 21; }
make_dir() { guard; mkdir "$1"; }
link() { guard; ln -s "$1" "$2"; }
put() { guard; printf '%s\n' "$2" > "$1"; }
prepare() {
    preflight
    printf B >&3
    IFS= read -r go <&3
    [ "$go" = GO ] || exit 26
    # MIUI may have selected file transfer while the app was confirming.
    preflight
    printf P >&3
    IFS= read -r arm <&3
    [ "$arm" = ARM ] || exit 27
    preflight
    if [ "$old" = adb ]; then setprop sys.usb.config none; fi
    wait_for released
    clean
    defaults
    config none
    debug_allowed && local_debug || exit 28
    setprop sys.usb.config "$target"
    if [ "$target" = linda,adb ]; then
        config "$target"
        debug_allowed && local_debug || exit 28
        setprop ctl.start adbd
        wait_for serial_ready
    fi
    vacant
    clean
    make_dir "$v"
    make_dir "$a"
    put "$v/streaming_interval" 1
    put "$v/streaming_maxpacket" 512
    make_dir "$v/control/header/h"
    link "$v/control/header/h" "$v/control/class/fs/h"
    make_dir "$v/streaming/uncompressed/yuyv"
    make_dir "$f"
    put "$f/wWidth" 320
    put "$f/wHeight" 240
    put "$f/dwMinBitRate" 29491200
    put "$f/dwMaxBitRate" 29491200
    put "$f/dwMaxVideoFrameBufferSize" 153600
    put "$f/dwDefaultFrameInterval" 416667
    put "$f/dwFrameInterval" 416667
    make_dir "$v/streaming/header/h"
    link "$v/streaming/uncompressed/yuyv" "$v/streaming/header/h/yuyv"
    for speed in fs hs; do link "$v/streaming/header/h" "$v/streaming/class/$speed/h"; done
    put "$a/c_chmask" 0
    put "$a/p_chmask" 1
    put "$a/p_srate" 48000
    put "$a/p_ssize" 2
    link "$v" "$c/f1"
    link "$a" "$c/f2"
    if [ "$target" = linda,adb ]; then link "$adb" "$c/f3"; fi
    put "$g/bDeviceClass" 0xef
    put "$g/bDeviceSubClass" 0x02
    put "$g/bDeviceProtocol" 0x01
    put "$g/idVendor" "$vid"
    put "$g/idProduct" "$pid"
    complete
    put "$g/UDC" musb-hdrc
    eqfile "$g/UDC" musb-hdrc
    exec ./linda-uvc supervised "$mode"
}
verify() {
    complete && eqfile "$g/UDC" musb-hdrc && eqfile "$bus/state" configured &&
    eqfile "$bus/current_speed" high-speed
}
# Only the fixed subtrees which were absent at preflight are ours.
drop_link() {
    if [ -L "$1" ]; then released && points "$1" "$2" && rm "$1" || exit 24; fi
}
teardown() {
    drop_link "$v/streaming/class/hs/h" "$v/streaming/header/h"
    drop_link "$v/streaming/class/fs/h" "$v/streaming/header/h"
    drop_link "$v/streaming/header/h/yuyv" "$v/streaming/uncompressed/yuyv"
    drop_link "$v/control/class/fs/h" "$v/control/header/h"
    for p in "$v/streaming/header/h" "$f" "$v/streaming/uncompressed/yuyv" "$v/control/header/h" "$a" "$v"; do
        if [ -d "$p" ]; then released && rmdir "$p" || exit 25; fi
    done
}
restore() {
    if original && clean; then return 0; fi
    if config "$target"; then
        owned || exit 22
        if ! bare; then eqfile "$g/UDC" musb-hdrc && layout || exit 22; fi
        config "$target"
        setprop sys.usb.config none
    fi
    config none || exit 22
    wait_for released
    # MIUI resets the class fields and VID on none. Restore PID even if cut mid-switch.
    released
    printf '%s\n' 0xff08 > "$g/idProduct"
    wait_for defaults
    # An unlinked function that cannot be removed must not strand the old ADB profile.
    failed=0
    ( set -e; teardown ) || failed=1
    released
    if [ "$old" = adb ]; then
        debug_allowed && local_debug && released || exit 28
        setprop sys.usb.config adb
    fi
    wait_for original
    [ "$failed" = 0 ] && clean
}
case "$1" in
    probe) preflight;;
    start) prepare;;
    confirm) verify && setprop sys.usb.state "$target" && state "$target";;
    check) verify && state "$target";;
    # A live session cannot already be in none unless someone else changed it.
    owner) config "$target";;
    restore-live) config "$target" || exit 29; restore;;
    restore) restore;;
    *) exit 5;;
esac
