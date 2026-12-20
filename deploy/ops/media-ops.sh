#!/bin/sh
# media-ops: watchdog and nightly backup for the IPTV engine container.
#
# The engine's own healthcheck only fetches a static page, so the container
# stays "healthy" when its embedded database has died. This loop probes a
# database-backed URL instead and restarts the container after repeated
# failures. All state lives in files under STATE_DIR so one iteration can be
# run and inspected on its own (MEDIA_OPS_ONESHOT=1), which is how the tests
# drive it.
set -u

PROBE_URL=${PROBE_URL:?set PROBE_URL to a database-backed endpoint}
TARGET_CONTAINER=${TARGET_CONTAINER:?set TARGET_CONTAINER}
PROBE_INTERVAL=${PROBE_INTERVAL:-60}
FAIL_THRESHOLD=${FAIL_THRESHOLD:-3}
COOLDOWN=${COOLDOWN:-600}
NOTIFY_WEBHOOK=${NOTIFY_WEBHOOK:-}
STATE_DIR=${STATE_DIR:-/state}
BACKUP_HOUR=${BACKUP_HOUR:-9}          # UTC; the stock image has no tzdata
BACKUP_SOURCES=${BACKUP_SOURCES:-}
BACKUP_DEST=${BACKUP_DEST:-}
BACKUP_KEEP=${BACKUP_KEEP:-7}
SQLITE3=${SQLITE3:-sqlite3}         # used for consistent copies of live SQLite files

mkdir -p "$STATE_DIR"
INCIDENTS="$STATE_DIR/incidents.jsonl"

now() { echo "${MEDIA_OPS_NOW:-$(date +%s)}"; }
fmt() { date -u -d "@$1" "+$2" 2>/dev/null || date -u -r "$1" "+$2"; }
get() { cat "$STATE_DIR/$1" 2>/dev/null || echo "${2:-0}"; }
put() { printf '%s\n' "$2" > "$STATE_DIR/$1"; }
esc() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr '\n' ' '; }

incident() { # event detail
    line=$(printf '{"at":"%s","event":"%s","target":"%s","detail":"%s"}' \
        "$(fmt "$(now)" %Y-%m-%dT%H:%M:%SZ)" "$1" "$(esc "$TARGET_CONTAINER")" "$(esc "$2")")
    printf '%s\n' "$line" >> "$INCIDENTS"
    if [ -n "$NOTIFY_WEBHOOK" ]; then
        wget -q -T 10 -O /dev/null --header 'Content-Type: application/json' \
            --post-data "$(printf '{"text":"media-ops: %s %s (%s)"}' "$1" "$(esc "$TARGET_CONTAINER")" "$(esc "$2")")" \
            "$NOTIFY_WEBHOOK" || true
    fi
}

probe() { wget -q -T 15 -O /dev/null "$PROBE_URL"; }

watchdog_tick() {
    t=$(now)
    if probe; then
        since=$(get down_since 0)
        if [ "$since" != "0" ]; then
            incident recovered "down for $((t - since))s"
            put down_since 0
        fi
        put failures 0
        return 0
    fi
    n=$(( $(get failures 0) + 1 ))
    put failures "$n"
    [ "$(get down_since 0)" = "0" ] && put down_since "$t"
    [ "$n" -lt "$FAIL_THRESHOLD" ] && return 0
    last=$(get last_restart 0)
    [ $((t - last)) -lt "$COOLDOWN" ] && return 0
    put last_restart "$t"
    put failures 0
    if docker restart "$TARGET_CONTAINER" >/dev/null 2>&1; then
        incident restart "$n consecutive probe failures"
    else
        incident restart_failed "$n consecutive probe failures; docker restart returned an error"
    fi
}

backup_db() { # src dest-dir: a consistent copy of a live SQLite database
    if command -v "$SQLITE3" >/dev/null 2>&1; then
        out="$2/$(basename "$1")"
        rm -f "$out"
        "$SQLITE3" "$1" "VACUUM INTO '$(printf '%s' "$out" | sed "s/'/''/g")'" 2>/dev/null \
            && [ "$("$SQLITE3" "$out" 'PRAGMA integrity_check' 2>/dev/null)" = ok ]
        return
    fi
    # Without sqlite3 the live files can only be copied, which can catch a write half-done.
    unsafe="$unsafe $(basename "$1")"
    for f in "$1" "$1-wal" "$1-shm"; do
        [ -f "$f" ] || continue
        cp -p "$f" "$2/" || return 1
    done
}

backup_tick() {
    [ -n "$BACKUP_DEST" ] && [ -n "$BACKUP_SOURCES" ] || return 0
    t=$(now)
    day=$(fmt "$t" %Y-%m-%d)
    [ "$(fmt "$t" %H | sed 's/^0//')" = "$BACKUP_HOUR" ] || return 0
    [ "$(get last_backup_day none)" = "$day" ] && return 0
    put last_backup_day "$day"
    dest="$BACKUP_DEST/$day"
    mkdir -p "$dest" || { incident backup_failed "cannot create $dest"; return 0; }
    copied=0; failed=""; unsafe=""
    for src in $BACKUP_SOURCES; do
        if [ -d "$src" ]; then
            # The newest entry: an engine archive, or a folder StreamHub's own backups made.
            newest=$(ls -t "$src" 2>/dev/null | grep -v -e '\.partial$' -e '^last\.json$' | head -n 1)
            if [ -n "$newest" ] && cp -Rp "$src/$newest" "$dest/"; then
                copied=$((copied + 1))
            else
                failed="$failed $src"
            fi
        elif [ -f "$src" ]; then
            if backup_db "$src" "$dest"; then copied=$((copied + 1)); else failed="$failed $src"; fi
        else
            failed="$failed $src"
        fi
    done
    # Keep the newest BACKUP_KEEP dated folders, but never prune after a failed night.
    if [ -z "$failed" ]; then
        ls -1d "$BACKUP_DEST"/20??-??-?? 2>/dev/null | sort | head -n "-$BACKUP_KEEP" | while read -r old; do
            rm -rf "$old"
        done
    fi
    if [ -n "$failed" ]; then
        incident backup_failed "$copied copied to $dest; failed:$failed"
    elif [ -n "$unsafe" ]; then
        incident backup_unsafe "$copied copied to $dest; live database copied without sqlite3:$unsafe (point BACKUP_SOURCES at StreamHub's backups folder instead)"
    else
        incident backup "$copied copied to $dest"
    fi
}

tick() { watchdog_tick; backup_tick; }

if [ "${MEDIA_OPS_ONESHOT:-0}" = "1" ]; then
    tick
    exit 0
fi
echo "media-ops: watching $TARGET_CONTAINER via $PROBE_URL every ${PROBE_INTERVAL}s"
while :; do
    tick
    sleep "$PROBE_INTERVAL"
done
