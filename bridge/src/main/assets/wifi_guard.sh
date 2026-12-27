# Android /system/bin/sh, run by Redmi ADB after mutual TLS only.
# stdin is a lease held by the app. No commands or socket data are read here.
set -u
port=37565
owner=$1
case "$owner" in ''|*[!0-9]*) exit 1;; esac
[ "$owner" -ge 10000 ] || exit 1
[ "$(id -u)" = 0 ] && [ "$(getprop ro.adb.secure)" = 1 ] &&
[ "$(getprop ro.build.version.sdk)" = 29 ] &&
[ "$(settings get global adb_enabled)" = 1 ] || exit 2
umask 077
record=/dev/linda-wifi-37565.lease
old=$(getprop service.adb.tcp.port)
case "$old" in
    ''|0|-1) ;;
    "$port")
        # A killed app may leave its own listener behind. Only recover our
        # root-owned lease, in this boot, after successful mutual TLS.
        [ -f "$record" ] && [ ! -L "$record" ] || exit 3
        read -r uid pid prior <"$record" || exit 3
        [ "$uid" = "$owner" ] || exit 3
        case "$pid" in ''|*[!0-9]*) exit 3;; esac
        [ ! -d "/proc/$pid" ] || exit 3
        case "$prior" in 0|-1) old=$prior;; *) exit 3;; esac
        ;;
    *) exit 3;;
esac
case "$(getprop persist.adb.tcp.port)" in ''|0|-1) ;; *) exit 3;; esac

# Dedicated fixed rules. Never flush a chain. A failure leaves the port blocked.
rule() {
    bin=$1; chain=$2; op=$3; shift 3
    table=filter
    [ "$chain" != PREROUTING ] || table=raw
    if [ "$op" = add ]; then
        "$bin" -w 2 -t "$table" -C "$chain" "$@" 2>/dev/null ||
        "$bin" -w 2 -t "$table" -I "$chain" 1 "$@" || return 1
    fi
    "$bin" -w 2 -t "$table" -C "$chain" "$@" || return 1
    if [ "$op" = check ]; then
        first=$("$bin" -w 2 -t "$table" -S "$chain" | grep "^-A $chain " | head -n 1)
        case "$first" in *"--dport $port "*"-j DROP") ;; *) return 1;; esac
    fi
}
guard() {
    for net in iptables ip6tables; do
        # A filter table reset must not open the listener to the LAN.
        rule "$net" PREROUTING "$1" ! -i lo -p tcp --dport "$port" -j DROP || return 1
        rule "$net" INPUT "$1" ! -i lo -p tcp --dport "$port" -j DROP || return 1
        rule "$net" OUTPUT "$1" -o lo -p tcp --dport "$port" -m owner ! --uid-owner "$owner" -j DROP || return 1
    done
}
restore() {
    trap - EXIT HUP INT TERM PIPE
    if [ "$(getprop service.adb.tcp.port)" = "$port" ]; then
        setprop service.adb.tcp.port "${old:--1}" || exit 7
        if [ "$(settings get global adb_enabled)" = 1 ]; then
            setprop ctl.restart adbd
        else
            setprop ctl.stop adbd
        fi
    fi
    rm -f "$record"
    # Keep narrow blocks until reboot, even during a failed adbd restart.
}
guard add && guard check || exit 4
echo "$owner $$ ${old:--1}" >"$record" || exit 4
trap restore EXIT
trap 'exit 1' HUP INT TERM PIPE
setprop service.adb.tcp.port "$port" && setprop ctl.restart adbd || exit 5
echo READY
while read -r -t 25 lease && [ "$lease" = keep ]; do
    [ "$(getprop service.adb.tcp.port)" = "$port" ] &&
    [ "$(settings get global adb_enabled)" = 1 ] && guard check || exit 6
    echo OK
done
