#!/system/bin/sh
# Disposable M5.1 failsafe. No screen access, no unrelated package changes.
marker="$1"
self="$2"
original_was_on="$3"
max_seconds=${4:-540}
case "$max_seconds" in ''|*[!0-9]*) exit 2;; esac
if [ "$max_seconds" -lt 540 ] || [ "$max_seconds" -gt 3600 ]; then exit 2; fi
# Use boot-relative seconds, not adjustable wall-clock time.
uptime_seconds() {
    read -r uptime rest < /proc/uptime || return 1
    seconds=${uptime%%.*}
    case "$seconds" in ''|*[!0-9]*) return 1;; esac
    printf '%s\n' "$seconds"
}
started=$(uptime_seconds) || exit 2
last_valid=$started
while [ -f "$marker" ]; do
    last=$(cat "$marker" 2>/dev/null)
    now=$(uptime_seconds) || { sleep 5; continue; }
    # If a read is transiently empty or invalid, retain the last known good
    # heartbeat instead of resetting to the original start and falsely expiring.
    case "$last" in
        ''|*[!0-9]*) ;;
        *) if [ "$last" -ge "$last_valid" ] && [ "$last" -le "$now" ]; then last_valid="$last"; fi;;
    esac
    [ -f "$marker" ] || break
    if [ $((now-last_valid)) -ge 120 ] || [ $((now-started)) -ge "$max_seconds" ]; then
        raw=$(settings get secure enabled_accessibility_services)
        restored=""
        found=0
        saveIFS="$IFS";IFS=:
        set -f
        for entry in $raw; do
            case "$entry" in
                null|None|'') continue;;
                com.zfdang.touchhelper.m0/*) continue;;
                com.zfdang.touchhelper/*) found=1;;
            esac
            if [ -z "$restored" ]; then restored="$entry"; else restored="$restored:$entry"; fi
        done
        IFS="$saveIFS"
        if [ "$original_was_on" = 1 ] && [ "$found" = 0 ]; then
            component=com.zfdang.touchhelper/com.zfdang.touchhelper.TouchHelperService
            if [ -z "$restored" ]; then restored="$component"; else restored="$restored:$component"; fi
        fi
        if [ -n "$restored" ]; then
            settings put secure enabled_accessibility_services "$restored" || exit 1
        else
            settings delete secure enabled_accessibility_services || exit 1
        fi
        pm uninstall com.zfdang.touchhelper.m0 >/dev/null 2>&1
        pm uninstall com.zfdang.touchhelper.m0fixture >/dev/null 2>&1
        rm -f "$marker" "$marker.next" "$self"
        exit 0
    fi
    sleep 5
done
rm -f "$marker.next" "$self"
