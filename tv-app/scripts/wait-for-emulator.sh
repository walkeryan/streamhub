#!/bin/sh
# Waits until the emulator has finished booting and has stayed online for a while, so the tests do not
# start on a device that drops offline a few seconds after it says it booted (seen on the API 34 TV image,
# whose graphics settle after boot_completed). An offline device is asked to reconnect.
set -u
steady=0
for _ in $(seq 1 90); do
  state=$(adb get-state 2>/dev/null || true)
  booted=$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  if [ "$state" = "device" ] && [ "$booted" = "1" ]; then
    steady=$((steady + 1))
    # Six checks in a row, five seconds apart: online and booted for half a minute.
    if [ "$steady" -ge 6 ]; then
      adb devices
      exit 0
    fi
  else
    steady=0
    [ "$state" = "offline" ] && adb reconnect offline >/dev/null 2>&1 || true
  fi
  sleep 5
done
echo "The emulator did not stay online after booting." >&2
adb devices
exit 1
