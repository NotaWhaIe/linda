#!/system/bin/sh
# One-shot enumeration test on angelican. Launched by Magisk, detached from adbd.
cd /data/adb/linda-usb-test || exit 1
[ "$(getprop ro.product.device)" = angelican ] || exit 1
[ "$(getprop sys.usb.state)" = adb ] && [ "$(getprop sys.usb.config)" = adb ] || exit 1
[ "$(cat /config/usb_gadget/g1/idProduct)" = 0xff08 ] || exit 1
restore() {
    setprop sys.usb.config none
    sleep 1
    setprop sys.usb.config adb
    sleep 3
    echo "restored $(getprop sys.usb.state)"
}
if [ "$1" = restore ]; then exit 1; fi
echo armed
sleep 3
trap restore EXIT
setprop sys.usb.config none
sleep 1
setprop sys.usb.config audio_source,adb
for i in 1 2 3 4 5 6; do
    sleep 3
    echo "$(getprop sys.usb.state) $(cat /sys/class/android_usb/android0/f_audio_source/pcm)"
    if [ "$i" = 2 ]; then
        cat /proc/asound/cards
        dumpsys media.audio_policy | grep -iE 'USB_ACCESSORY|USB Host Out' | head -15
    fi
done
