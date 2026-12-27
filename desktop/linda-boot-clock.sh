#!/system/bin/sh
# Magisk late_start. Only once per boot, only on the personal MIUI build.
# No permanent keyguard settings, stored credentials or simulated gestures.
set -u
PATH=/system/bin:/system/xbin
export PATH
umask 077
component=com.skycatslab.lindaai/com.skycatslab.angelika.MainActivity
log_event() {
    if [ "$check_only" = 0 ]; then
        read -r up rest </proc/uptime
        echo "$up $1" >> /dev/linda-boot-clock.once/status
    fi
}
stop_clock() { log_event "$1"; exit 0; }
[ "$(id -u)" = 0 ] && [ "$(getprop ro.product.device)" = angelican ] &&
    [ "$(getprop ro.build.version.sdk)" = 29 ] || exit 1
case "${1:-}" in
    check) check_only=1 ;;
    '') check_only=0 ;;
    *) exit 2 ;;
esac
if [ "$check_only" = 0 ]; then
    mkdir /dev/linda-boot-clock.once 2>/dev/null || exit 0
    # Android cmd passes stdio to system_server. A private /dev file causes a
    # Binder "Failed transaction" even if cmd exits 0. Keep status writes separate.
    exec </dev/null >/dev/null 2>&1
    log_event started
fi
# All reads must positively identify a non-secure swipe screen on user 0.
policy_safe() {
    [ "$(am get-current-user)" = 0 ] &&
        [ "$(am get-started-user-state 0)" = RUNNING_UNLOCKED ] || return 1
    policy=$(dumpsys window policy) || return 1
    for field in systemIsReady=true bootCompleted=true secure=false mSimSecure=false mCurrentUserId=0; do
        echo "$policy" | grep -Eq "^[[:space:]]*$field[[:space:]]*$" || return 1
    done
    calls=$(dumpsys telephony.registry | grep -E '^[[:space:]]*mCallState=') || return 1
    echo "$calls" | grep -qvE '^[[:space:]]*mCallState=0[[:space:]]*$' && return 1
    return 0
}
visible() { echo "$policy" | grep -Eq "^[[:space:]]*showing=$1[[:space:]]*$"; }
resumed() {
    dumpsys activity activities | awk '/mResumedActivity: ActivityRecord/ {print $4;exit}'
}
n=0
while [ "$(getprop sys.boot_completed)" != 1 ]; do
    n=$((n+1)); [ "$n" -lt 100 ] || stop_clock timeout
    sleep 2
done
if [ "$check_only" = 0 ]; then
    log_event android_started
    # MIUI still initializes Keyguard and the launcher during BOOT_COMPLETED.
    # Wait for the voice service, then allow the launcher to settle.
    n=0
    until dumpsys activity services com.skycatslab.lindaai | grep -q 'ServiceRecord.*CassandraListeningService'; do
        n=$((n+1)); [ "$n" -lt 15 ] || break
        sleep 4
    done
    sleep 6
    log_event check_keyguard
    n=0
    until dumpsys window policy | grep -Eq '^[[:space:]]*bootCompleted=true[[:space:]]*$'; do
        n=$((n+1)); [ "$n" -lt 24 ] || stop_clock keyguard_not_ready
        sleep 2
    done
fi
[ "$(cmd package list packages -U com.skycatslab.lindaai)" = 'package:com.skycatslab.lindaai uid:10208' ] ||
    stop_clock different_package
policy_safe || stop_clock protected_or_not_ready
if [ "$check_only" = 1 ]; then
    echo "checked $(resumed)"
    exit 0
fi
if visible true; then
    /system/bin/wm dismiss-keyguard || stop_clock dismiss_failed
    log_event dismiss_requested
    sleep 2
fi
policy_safe && visible false || stop_clock still_locked
case "$(resumed)" in
    "$component") stop_clock already_open ;;
    com.miui.home/.launcher.Launcher) ;;
    *) stop_clock other_activity ;;
esac
/system/bin/am start --user 0 -n "$component" >/dev/null || stop_clock start_failed
sleep 3
[ "$(resumed)" = "$component" ] && stop_clock clock_open
stop_clock check_activity
