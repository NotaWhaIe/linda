#!/system/bin/sh
# One supervised run on angelican. Never change persistent ACC settings.
umask 077
dir=/data/adb/jarvis-wear
cd /sys/class/power_supply/battery || exit 1
online=/sys/class/power_supply/usb/online
read_state() {
    read -r sec rest < /proc/uptime && sec=${sec%.*} &&
    read -r pct < capacity && read -r ua < current_now &&
    read -r temp < temp && read -r uv < voltage_now &&
    read -r usb < "$online" && read -r health < health &&
    [ "$usb" = 1 ] && [ "$health" = Good ] &&
    [ "$temp" -ge 150 ] && [ "$temp" -lt 390 ] &&
    [ "$uv" -gt 3500000 ] && [ "$pct" -gt 20 ]
}
restore() {
    echo "Restoring USB $(date)"
    echo 1 > charging_enabled
    /dev/acc -D start </dev/null >/dev/null 2>&1 &
}
if [ "$1" = guard ]; then
    while [ -e "$dir/running" ]; do
        if ! kill -0 "$2" || ! read_state || [ "$sec" -ge "$3" ] ||
           [ -e "$dir/stop-test" ]; then
            rm -f "$dir/running"
            sleep 7
            /dev/acc -D | grep -q 'is running' || restore
            exit
        fi
        sleep 5
    done
    exit
fi
[ "$(getprop ro.product.device)" = angelican ] && read_state &&
    [ "$pct" -ge 48 ] && [ "$pct" -le 51 ] &&
    [ ! -e "$dir/stop-test" ] && [ ! -e "$dir/running" ] || exit 2
/dev/acc -D | grep -q 'is running' || exit 3
deadline=$((sec+14400))
echo $$ > "$dir/running" || exit 4
cleanup() {
    trap - EXIT INT TERM
    restore
    sleep 4
    /dev/acc -D | grep -q 'is running' || restore
    rm -f "$dir/running"
}
trap cleanup EXIT
trap 'exit 1' INT TERM
sh "$0" guard $$ "$deadline" &
guard=$!
/dev/acc -D stop || exit 5
sleep 2
read_state && kill -0 "$guard" || exit 6
echo 0 > charging_enabled || exit 7
sleep 4
: > "$dir/trial"
while [ -e "$dir/running" ] && kill -0 "$guard" && [ ! -e "$dir/stop-test" ]; do
    read_state || break
    [ "$sec" -lt "$deadline" ] && [ "$ua" -lt 0 ] || break
    echo "$sec $pct $ua $temp" >> "$dir/trial" || break
    echo "$sec $pct $ua $temp $uv"
    sleep 5
done
echo "End $sec $pct $ua $temp $uv"
if [ -s "$dir/trial" ]; then
    cp "$dir/trial" "$dir/new" && mv "$dir/new" "$dir/last"
fi
