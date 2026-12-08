#!/usr/bin/env bash
# Helper for Couch Launcher. Usage: scripts/tv.sh <command>
#   connect <ip>   connect adb to the TV over the network (port 5555) and remember it
#   deploy         build debug APK, install and open it
#   shot [file]    screenshot the TV to shots/
#   packages       list installed third-party packages
#   home-off       make Couch Launcher the Home screen (disables Google TV home only if needed)
#   home-on        undo: bring the Google TV home back
#   yt-install     install TizenTube (YouTube without ads, official release from GitHub)
#   yt-restart     restart YouTube on the TV
#   speaker-on     let the home screen switch between the Bluetooth speaker and the TV
#   keys-on        make the remote's YouTube button open our YouTube (keys-off: undo)
#   keys-check     YouTube button opens the wrong YouTube? shows what's off
#   debloat        switch off the TV's trackers, ads and junk in scripts/debloat.txt (nothing is uninstalled)
#   debloat-undo   switch back on everything debloat switched off
#   debloat-check  after a TV update: show junk that got switched back on (debloat again to fix)
#   data-backup    copy the saved watch time from the TV to backups/ and OneDrive
#   data-restore <file>  put a backup back on the TV (after a reinstall)
set -euo pipefail
cd "$(dirname "$0")/.."
ADB="${ADB:-$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe}"
PKG=nl.reijm.banklaunchtv
YT=io.gh.reisxd.tizentube.cobalt
STOCK_HOME=(com.google.android.apps.tv.launcherx com.google.android.tungsten.setupwraith)
# The TV's address lives in .tv (not in git); "connect <ip>" writes it.
TV="${TV:-$(cat .tv 2>/dev/null || true)}"
if [ -z "$TV" ] && [ "${1:-}" != connect ] && [ -n "${1:-}" ]; then
  echo "Which TV? Run once: scripts/tv.sh connect <ip of the TV>"; exit 1
fi
[ -n "$TV" ] && export ANDROID_SERIAL="${ANDROID_SERIAL:-$TV}"
top() { "$ADB" shell dumpsys activity activities | grep -m1 -E "topResumedActivity|mResumedActivity"; }
is_ours() { top | grep -q "$PKG"; }
DEBLOAT_DONE=backups/debloat-done.txt   # what "debloat" switched off on this TV, for undo
junk_list() { sed 's/#.*//' scripts/debloat.txt | tr -d ' \r' | grep -v '^$'; }
SVC="$PKG/.RemoteKeys"
a11y() { "$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r'; }
# Off and on again: Android only (re)connects the button service when the setting changes,
# so after a reinstall or a crash this brings it back.
keys_on() {
  cur=$(a11y)
  rest=$(echo "$cur" | tr ':' '\n' | grep -vx "$SVC" | grep -vx null | paste -sd: - || true)
  "$ADB" shell settings put secure enabled_accessibility_services "${rest:-null}"
  "$ADB" shell settings put secure enabled_accessibility_services "${rest:+$rest:}$SVC"
  "$ADB" shell settings put secure accessibility_enabled 1
  # Lets the home screen switch the buttons back on itself when the TV drops them.
  "$ADB" shell pm grant $PKG android.permission.WRITE_SECURE_SETTINGS || true
}
is_enabled() { "$ADB" shell pm list packages -e "$1" | tr -d '\r' | grep -qx "package:$1"; }

case "${1:-}" in
  connect)  "$ADB" connect "$2:5555" && echo "$2:5555" > .tv ;;
  deploy)   ./gradlew assembleDebug -q && "$ADB" install -r app/build/outputs/apk/debug/app-debug.apk \
              && "$ADB" shell appops set $PKG GET_USAGE_STATS allow \
              && "$ADB" shell am start -n $PKG/.MainActivity
            # A reinstall can leave the remote buttons disconnected; reconnect them if they were on.
            case "$(a11y)" in *"$SVC"*) keys_on; echo "Remote buttons: reconnected" ;; esac ;;
  shot)     mkdir -p shots; f="shots/${2:-tv-$(date +%H%M%S)}.png"; "$ADB" exec-out screencap -p > "$f"; echo "$f" ;;
  packages) "$ADB" shell pm list packages -3 | sort ;;
  home-off)
    "$ADB" shell cmd package set-home-activity "$PKG/.MainActivity" || true
    "$ADB" shell input keyevent 3; sleep 3
    for p in "${STOCK_HOME[@]}"; do
      is_ours && break
      echo "Home still goes elsewhere; disabling $p"
      "$ADB" shell pm disable-user --user 0 "$p"
      "$ADB" shell input keyevent 3; sleep 3
    done
    is_ours && echo "Couch Launcher is now the Home screen." || { echo "Not switched:"; top; } ;;
  home-on)
    for p in "${STOCK_HOME[@]}"; do "$ADB" shell pm enable "$p"; done
    "$ADB" shell input keyevent 3 ;;
  yt-install)
    # The official TizenTube Cobalt (YouTube without ads); updates itself after this.
    mkdir -p build
    gh release download -R reisxd/TizenTubeCobalt -p cobalt-arm.apk -O build/tizentube.apk --clobber
    "$ADB" install -r build/tizentube.apk ;;
  yt-restart)
    "$ADB" shell am force-stop $YT; "$ADB" shell monkey -p $YT -c android.intent.category.LAUNCHER 1 >/dev/null ;;
  speaker-on)
    "$ADB" shell pm grant $PKG android.permission.BLUETOOTH_CONNECT && echo "Speaker switch allowed" ;;
  keys-on)
    # Our accessibility service takes over the YouTube button (see RemoteKeys.kt).
    keys_on
    echo "YouTube button: on" ;;
  keys-check)
    ok=1
    case "$(a11y)" in *"$SVC"*) echo "ok   button service switched on" ;;
      *) echo "OFF  button service is switched off: run scripts/tv.sh keys-on"; ok=0 ;; esac
    dump=$("$ADB" shell dumpsys accessibility | tr -d '\r')
    if echo "$dump" | grep -i "crashed services" | grep -q "RemoteKeys"; then
      echo "OFF  button service crashed: run scripts/tv.sh keys-on"; ok=0
    elif echo "$dump" | grep -i "bound services" | grep -q "Couch Launcher"; then
      echo "ok   button service running"
    else
      echo "OFF? button service not seen running: run scripts/tv.sh keys-on"; ok=0
    fi
    if "$ADB" shell dumpsys package $PKG | grep -q "WRITE_SECURE_SETTINGS: granted=true"; then
      echo "ok   home screen may switch the buttons back on"
    else echo "OFF  home screen can't switch the buttons back on: run scripts/tv.sh keys-on"; ok=0; fi
    if is_enabled $YT; then echo "ok   TizenTube installed"
    else echo "OFF  TizenTube not installed or switched off: run scripts/tv.sh yt-install"; ok=0; fi
    [ $ok = 1 ] && echo "All fine. Still the wrong YouTube? Press the button, then: $ADB logcat -d -s BankLaunch | tail" ;;
  keys-off)
    svc="$PKG/.RemoteKeys"
    cur=$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')
    new=$(echo "$cur" | tr ':' '\n' | grep -vx "$svc" | paste -sd: - || true)
    "$ADB" shell settings put secure enabled_accessibility_services "${new:-null}"
    "$ADB" shell pm revoke $PKG android.permission.WRITE_SECURE_SETTINGS || true
    echo "YouTube button: back to the TV's own" ;;
  data-backup)
    # The TV keeps only ~10 days of detail; everything older lives in this one file.
    mkdir -p backups
    out="backups/watch-time-$(date +%Y-%m-%d).xml"
    "$ADB" exec-out run-as $PKG cat shared_prefs/usage_days.xml > "$out"
    grep -q '<map' "$out" && echo "Saved $out ($(grep -c 'name="d:' "$out") days)" || { echo "Backup failed"; rm -f "$out"; exit 1; }
    # A copy off this PC: OneDrive, next to the signing key.
    od="$USERPROFILE/OneDrive/Projects/Couch Launcher/Backups"
    [ -d "$od" ] && cp "$out" "$od/" && echo "Copied to OneDrive" ;;
  data-restore)
    export MSYS_NO_PATHCONV=1  # Git Bash: keep /data/... as a TV path
    [ -f "${2:-}" ] || { echo "Usage: scripts/tv.sh data-restore backups/watch-time-<date>.xml"; exit 1; }
    "$ADB" shell am force-stop $PKG
    "$ADB" push "$2" /data/local/tmp/usage_days.xml >/dev/null
    "$ADB" shell "run-as $PKG sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/usage_days.xml shared_prefs/usage_days.xml'"
    "$ADB" shell rm /data/local/tmp/usage_days.xml
    "$ADB" shell am start -n $PKG/.MainActivity >/dev/null
    echo "Restored $2" ;;
  debloat)
    # Only touches packages that are on now, and remembers them, so undo doesn't
    # switch on things that were already off from the factory.
    mkdir -p backups; touch "$DEBLOAT_DONE"
    for p in $(junk_list); do
      if is_enabled "$p"; then
        "$ADB" shell pm disable-user --user 0 "$p" >/dev/null && echo "off  $p" \
          && { grep -qx "$p" "$DEBLOAT_DONE" || echo "$p" >> "$DEBLOAT_DONE"; }
      fi
    done
    echo "Done. Switched off so far: $(wc -l < "$DEBLOAT_DONE") (undo: scripts/tv.sh debloat-undo)" ;;
  debloat-undo)
    [ -s "$DEBLOAT_DONE" ] || { echo "Nothing to undo ($DEBLOAT_DONE is empty)"; exit 0; }
    while read -r p; do "$ADB" shell pm enable "$p" >/dev/null && echo "on   $p"; done < "$DEBLOAT_DONE"
    rm "$DEBLOAT_DONE" ;;
  debloat-check)
    back=0
    for p in $(junk_list); do is_enabled "$p" && { echo "back on: $p"; back=1; }; done
    [ $back = 0 ] && echo "All junk is still off." || echo "Run scripts/tv.sh debloat to switch it off again." ;;
  *) sed -n '2,17p' "$0" ;;
esac
