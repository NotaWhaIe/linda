#!/system/bin/sh
# Magisk late_start service. Read only the gauge. No wakelock.
umask 077
dir=/data/adb/jarvis-wear
mkdir -p "$dir" || exit 1
cd "$dir" || exit 1
cd /sys/class/power_supply || exit 1
echo $$ > "$dir/pid"
active=0
while true; do
    if read -r online < charger/online && [ "$online" = 0 ]; then
        if [ "$active" = 0 ]; then
            : > "$dir/current"
            active=1
            count=0
        fi
        if read -r sec rest < /proc/uptime &&
           read -r pct < battery/capacity &&
           read -r ua < battery/current_now &&
           read -r temp < battery/temp && [ "$count" -lt 10000 ]; then
            echo "${sec%.*} $pct $ua $temp" >> "$dir/current"
            count=$((count+1))
        fi
        sleep 10
    else
        if [ "$active" = 1 ]; then
            mv "$dir/current" "$dir/last"
            active=0
        fi
        sleep 30
    fi
done
