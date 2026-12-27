#!/usr/bin/env bash
# Offline stub only. Never invoke root commands, real iptables or ADB.
set -eu
cd "$(dirname "$0")"
mock=$(mktemp -d)
trap 'rm -rf "$mock"' EXIT
id() { echo 0; }
settings() { echo 1; }
getprop() {
    case "$1" in
        ro.adb.secure) echo "$secure";;
        ro.build.version.sdk) echo 29;;
        service.adb.tcp.port) cat "$mock/port";;
        *) echo "";;
    esac
}
setprop() {
    echo "$*" >> "$mock/changes"
    if [ "$1" = service.adb.tcp.port ]; then echo "$2" > "$mock/port"; fi
    if [ "$mode" = loss ] && [ "$1" = ctl.restart ]; then rm -f "$mock/v6.raw.PREROUTING"; fi
}
iptables() { net v4 "$@"; }
ip6tables() { net v6 "$@"; }
net() {
    local file="$mock/$1.$5.$7" op=$6 chain=$7
    if [ "$mode" = no6 ] && [ "$1" = v6 ]; then return 1; fi
    case "$op" in
        -C) test -f "$file";;
        -I) shift 8; echo "-A $chain $*" > "$file";;
        -S) cat "$file";;
        *) return 1;;
    esac
}
sed 's|^record=/dev/.*|record="$mock/lease"|' ../bridge/src/main/assets/wifi_guard.sh >"$mock/guard.sh"
grep -q '^record="$mock/lease"$' "$mock/guard.sh"
for mode in insecure occupied no6 loss normal unowned live foreign stale; do
    secure=1
    [ "$mode" != insecure ] || secure=0
    echo -1 > "$mock/port"
    if [ "$mode" = occupied ]; then echo 12345 > "$mock/port"; fi
    rm -f "$mock/lease"
    case "$mode" in
        unowned|live|foreign|stale) echo 37565 >"$mock/port";;
    esac
    case "$mode" in
        live) echo "10123 $$ -1" >"$mock/lease";;
        foreign) echo "10124 99999999 -1" >"$mock/lease";;
        stale) echo "10123 99999999 -1" >"$mock/lease";;
    esac
    : > "$mock/changes"
    code=0
    ( set -- 10123; source "$mock/guard.sh" ) <<< keep > "$mock/output" || code=$?
    case "$mode" in
        insecure|occupied|no6|unowned|live|foreign) test "$code" != 0 && test ! -s "$mock/changes" || exit 1;;
        loss|normal|stale)
            if [ "$mode" = loss ]; then test "$code" = 6; else grep -q '^OK$' "$mock/output"; fi
            test "$(cat "$mock/port")" = -1
            test ! -f "$mock/lease"
            test "$(grep -c 'ctl.restart adbd' "$mock/changes")" = 2;;
    esac
    echo "$mode passed"
done
