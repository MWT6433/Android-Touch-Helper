#!/system/bin/sh
# Disposable M5.1 failsafe. No screen access, no unrelated package changes.
marker="$1"
self="$2"
original_was_on="$3"
max_seconds=${4:-540}
case "$max_seconds" in ''|*[!0-9]*) exit 2;; esac
if [ "$max_seconds" -lt 540 ] || [ "$max_seconds" -gt 3600 ]; then exit 2; fi
started=$(date +%s)
while [ -f "$marker" ]; do
    last=$(cat "$marker" 2>/dev/null)
    now=$(date +%s)
    case "$last" in ''|*[!0-9]*) last="$started";; esac
    if [ $((now-last)) -ge 120 ] || [ $((now-started)) -ge "$max_seconds" ]; then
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
        rm -f "$marker" "$self"
        exit 0
    fi
    sleep 5
done
rm -f "$self"
