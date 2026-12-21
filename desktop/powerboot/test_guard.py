"""Run an isolated copy of the charge guard under Android sh, without root."""
from pathlib import Path
import subprocess

serial = (Path(__file__).resolve().parents[1] / "redmi.serial").read_text(encoding="ascii").strip()
if not serial.isalnum():
    raise ValueError("Invalid Redmi serial")
ADB = [r"C:\android_dev\platform-tools\adb.exe", "-s", serial]
source = Path(__file__).with_name("jarvis-charge.sh").read_text()
source = (source.replace("/sys/", "./sys/").replace("/proc/", "./proc/")
          .replace("/cache/jarvis-boot-attempt", "./marker")
          .replace("setprop sys.powerctl reboot", 'echo "requested $scenario $seconds"')
          .replace("&& sync", "&& fake_sync"))
assert "setprop" not in source and "sys.powerctl" not in source
fixture = r'''
set -e
dir=$(mktemp -d /data/local/tmp/charge-test.XXXXXXXX) || exit 1
cd "$dir" || exit 1
mkdir -p sys/class/BOOT/BOOT/boot sys/class/power_supply/{battery,charger} sys/devices/platform/charger proc
getprop() {
    case "$1" in
        ro.bootmode) echo "$mode";;
        ro.boot.bootreason) echo "$reason";;
        ro.product.device) echo angelican;;
        ro.hardware) echo mt6765;;
        sys.boot_completed) echo 0;;
        init.svc.fuelgauged) echo "$fuel";;
    esac
}
sleep() {
    seconds=$((seconds+$1))
    if [ "$seconds" -gt "$limit" ]; then exit 0; fi
    if [ "$gap" = "$seconds" ]; then seconds=$((seconds+30)); fi
    if [ "$seconds" -ge 86400 ] && [ "$ready" = 0 ]; then
        ready=1
        case "$scenario" in
            depleted|slow)
                echo 8 > sys/class/BOOT/BOOT/boot/boot_mode
                echo 20 > sys/class/power_supply/battery/capacity
                echo 3800000 > sys/class/power_supply/battery/voltage_now;;
        esac
    fi
    if [ "$scenario" = dip ] && [ "$seconds" = 30 ]; then
        echo 9 > sys/class/BOOT/BOOT/boot/boot_mode
    elif [ "$scenario" = dip ] && [ "$seconds" = 60 ]; then
        echo 8 > sys/class/BOOT/BOOT/boot/boot_mode
    elif [ "$scenario" = weak ] && [ "$seconds" = 30 ]; then
        echo 4100 > sys/devices/platform/charger/ADC_Charger_Voltage
    elif [ "$scenario" = weak ] && [ "$seconds" = 60 ]; then
        echo 4900 > sys/devices/platform/charger/ADC_Charger_Voltage
    fi
    echo "$seconds 0" > proc/uptime
}
fake_sync() {
    if [ "$scenario" = sync_fail ]; then return 1; fi
    if [ "$scenario" = relapse ]; then
        echo 9 > sys/class/BOOT/BOOT/boot/boot_mode
    fi
}
run() (
    set +e
    seconds=0
    ready=0
    echo "$kpoc" > sys/class/BOOT/BOOT/boot/boot_mode
    echo "$vbus" > sys/devices/platform/charger/ADC_Charger_Voltage
    echo "$online" > sys/class/power_supply/charger/online
    echo 1 > sys/class/power_supply/battery/present
    echo "$health" > sys/class/power_supply/battery/health
    echo "$pct" > sys/class/power_supply/battery/capacity
    echo "$temp" > sys/class/power_supply/battery/temp
    echo "$uv" > sys/class/power_supply/battery/voltage_now
    echo "/dev/block/platform/bootdevice/by-name/cache /cache ext4 $access,seclabel 0 0" > proc/mounts
    # GUARD
)
mode=charger reason=usb kpoc=8 vbus=4900 pct=50 temp=310 access=rw gap=0
scenario=base limit=70 fuel=running uv=3900000 online=1 health=Good
(mode=normal; run)
(reason=reboot; run)
(kpoc=9; run)
(pct=5; run)
(temp=420; run)
(vbus=4150; run)
(access=ro; run)
(gap=20; run)
(fuel=stopped; run)
(online=0; run)
(health=Overheat; run)
(pct=invalid; run 2>/dev/null)
(kpoc=unknown; run)
(pct=19; run)
(uv=3450000; run)
(scenario=still_low; kpoc=9; limit=86500; run)
test ! -e marker
(scenario=depleted; kpoc=9; pct=0; uv=3200000; limit=86500; run)
test -d marker
rmdir marker
(scenario=slow; pct=19; limit=86500; run)
test -d marker
rmdir marker
(scenario=dip; limit=100; run)
test -d marker
rmdir marker
(scenario=weak; limit=100; run)
test -d marker
rmdir marker
(scenario=suspend; gap=20; limit=100; run)
test -d marker
rmdir marker
(scenario=relapse; run || true)
test -d marker
run
rmdir marker
(scenario=sync_fail; run || true)
test -d marker
run
rmdir marker
run
test -d marker
run
rmdir marker
rm proc/mounts proc/uptime sys/class/BOOT/BOOT/boot/boot_mode sys/devices/platform/charger/ADC_Charger_Voltage
rm sys/class/power_supply/charger/online sys/class/power_supply/battery/{present,health,capacity,temp,voltage_now}
rmdir sys/class/power_supply/{battery,charger} sys/class/power_supply sys/class/BOOT/BOOT/boot sys/class/BOOT/BOOT sys/class/BOOT sys/class sys/devices/platform/charger sys/devices/platform sys/devices sys proc
cd /
rmdir "$dir"
echo done
'''
output = subprocess.check_output(ADB + ["shell", "sh"], timeout=60,
                                 input=fixture.replace("# GUARD", source).encode())
assert output.splitlines() == [b"requested depleted 86435", b"requested slow 86435",
                               b"requested dip 90", b"requested weak 90", b"requested suspend 80",
                               b"requested base 35", b"done"], output
print("Guard passed, including 24 h at low power and 24 h below 20%.")
