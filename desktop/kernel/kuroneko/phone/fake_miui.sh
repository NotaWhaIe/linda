# Replaces only Android and kernel operations in a private scratch tree.
g=$PWD/g1
bus=$PWD/controller
getenforce() { if [ -e permissive ]; then echo Permissive; else echo Enforcing; fi; }
uname() { echo 4.9.190-perf-lindalab; }
getprop() { IFS= read -r value < "prop/$1" && echo "$value"; }
sleep() { command sleep 0.003; }
cat() {
    if [ -f fail-read ] && [ "$1" = "$g/UDC" ]; then return 1; fi
    if [ -s "$1" ]; then IFS= read -r txt < "$1" && echo "$txt"; else test -f "$1"; fi
}
step=0
point() {
    step=$((step+1))
    echo "$step $1" >> trace
    if [ "$step" = "$CUT" ]; then kill -9 $$; fi
}
setprop() {
    point "setprop-$2"
    echo "$2" > "prop/$1"
    if [ "$1" = ctl.start ]; then
        [ "$2" = adbd ] && config linda,adb || exit 47
        if [ ! -e no-ffs ]; then
            echo running > prop/init.svc.adbd
            echo 1 > prop/sys.usb.ffs.ready
        fi
        return 0
    fi
    if [ "$1" != sys.usb.config ]; then return; fi
    case "$2" in
      none)
        command rm -f "$c/f1" "$c/f2" "$c/f3"
        echo > "$g/UDC"
        echo stopped > prop/init.svc.adbd
        echo 0 > prop/sys.usb.ffs.ready
        for field in bDeviceClass bDeviceProtocol bDeviceSubClass; do echo 0x00 > "$g/$field"; done
        echo 0x2717 > "$g/idVendor"
        echo none > prop/sys.usb.state
        if [ -f kill-at-restore ] && [ "$1" = sys.usb.config ]; then
            command mv kill-at-restore restoring
            command sleep 0.3
        fi;;
      adb)
        echo running > prop/init.svc.adbd
        echo 1 > prop/sys.usb.ffs.ready
        command ln -s "$adb" "$c/f1"
        echo musb-hdrc > "$g/UDC"
        echo adb > prop/sys.usb.state;;

    esac
}
mkdir() {
    command mkdir "$1"
    if [ "$1" = "$v" ]; then
        for d in control/header control/class/fs streaming/uncompressed streaming/header streaming/class/fs streaming/class/hs; do
            command mkdir -p "$1/$d"
        done
    fi
}
rmdir() {
    case "$1" in
        "$f") command rm -f "$f"/wWidth "$f"/wHeight "$f"/dw*;;
        "$v") command rm -f "$v"/streaming_*
           command rmdir "$v/control/header" "$v/control/class/fs" "$v/control/class" "$v/control" \
            "$v/streaming/header" "$v/streaming/class/fs" "$v/streaming/class/hs" "$v/streaming/class" \
            "$v/streaming/uncompressed" "$v/streaming";;
        "$a") command rm -f "$a"/c_chmask "$a"/p_*;;
    esac
    command rmdir "$1"
}
