#!/system/bin/sh
# Only for Redmi angelican. Never enter late-init with a KPOC kernel.
PATH=/system/bin
export PATH
umask 077
marker=/cache/jarvis-boot-attempt
context_ok() {
    [ "$(getprop ro.bootmode)" = charger ] &&
    [ "$(getprop ro.boot.bootreason)" = usb ] &&
    [ "$(getprop ro.product.device)" = angelican ] &&
    [ "$(getprop ro.hardware)" = mt6765 ] &&
    [ "$(getprop sys.boot_completed)" != 1 ]
}
normal_charge() {
    read -r mode_id < /sys/class/BOOT/BOOT/boot/boot_mode &&
    [ "$mode_id" = 8 ]
}
cache_ok() {
    grep -q '^/dev/block/platform/bootdevice/by-name/cache /cache ext4 rw,' /proc/mounts
}
power_ok() {
    base=/sys/class/power_supply
    read -r online < "$base/charger/online" &&
    read -r present < "$base/battery/present" &&
    read -r health < "$base/battery/health" &&
    read -r pct < "$base/battery/capacity" &&
    read -r temp < "$base/battery/temp" &&
    read -r uv < "$base/battery/voltage_now" &&
    read -r vbus < /sys/devices/platform/charger/ADC_Charger_Voltage &&
    [ "$online" = 1 ] && [ "$present" = 1 ] && [ "$health" = Good ] &&
    [ "$pct" -ge 20 ] && [ "$pct" -le 100 ] &&
    [ "$temp" -ge 100 ] && [ "$temp" -le 390 ] &&
    [ "$uv" -ge 3750000 ] && [ "$uv" -le 4500000 ] &&
    [ "$vbus" -ge 4500 ] && [ "$vbus" -le 5500 ] &&
    [ "$(getprop init.svc.fuelgauged)" = running ]
}
context_ok || exit 0
stable=0
previous=0
delay=5
while :; do
    sleep "$delay" || exit 1
    # A cold, depleted phone may stay in low-power charging indefinitely.
    # Wait for the firmware to release that mode. Never force it.
    if ! normal_charge; then
        stable=0
        delay=30
        continue
    fi
    read -r uptime rest < /proc/uptime || exit 1
    now=${uptime%.*}
    [ "$((now - previous))" -le 8 ] || stable=0
    previous=$now
    if power_ok && cache_ok; then
        [ ! -e "$marker" ] || exit 0
        delay=5
        stable=$((stable + 1))
        [ "$stable" -ge 7 ] || continue
        context_ok && normal_charge && cache_ok && mkdir "$marker" && sync &&
            power_ok && context_ok && normal_charge && setprop sys.powerctl reboot
        exit $?
    fi
    stable=0
    delay=30
done
