#!/bin/bash
# Runs the app of app.sh in the emulator, with a real media server on this computer.
here=$(cd "$(dirname "$0")" && pwd); cd "${RUNNER_TEMP:-/tmp}"
id=io.amarwave.test.calltest
node "$here/server.mjs" > server.log 2>&1 &
ip=$(hostname -I | awk '{print $1}') # only this network card, otherwise it may listen on the one of Docker
livekit-server --dev --bind 0.0.0.0 --node-ip "$ip" --config-body "rtc: {ips: {includes: [$ip/32]}}" > media.log 2>&1 &
sudo tcpdump -Z root -U -i any -w net.log 'tcp port 7881 or (udp port 7882 and udp[8] < 4)' 2> /dev/null & # how calls connect
sleep 2
lk room join --url ws://localhost:7880 --api-key devkey --api-secret secret --identity sara --publish-demo test > sara.log 2>&1 &
post() { curl -s -X POST -d "$2" "localhost:4500$1" > /dev/null; }
until_() { for _ in $(seq "${2:-60}"); do grep -qE "$1" server.log && return 0; sleep 1; done; echo "NOT SEEN: $1"; return 1; }
count() { grep -cE "$1" server.log; }
shot() { adb exec-out screencap -p > "shot-$1.png"; }
tap() { # the button with this text
  for _ in $(seq 15); do
    adb shell uiautomator dump /sdcard/u.xml > /dev/null 2>&1
    at=$(adb shell cat /sdcard/u.xml | tr '>' '\n' | grep -iE "text=\"$1\"" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | tr -c '0-9\n' ' ')
    [ -n "$at" ] && { set -- $at; adb shell input tap $((($1 + $3) / 2)) $((($2 + $4) / 2)); return 0; }
    sleep 1
  done; echo "NO BUTTON $1"; return 1
}
push() { adb shell "am broadcast -n $id/.Knock --es amarwave_call '$1'" > /dev/null; }
close() { for _ in $(seq 15); do adb shell am kill $id; sleep 1; adb shell pidof $id > /dev/null || return 0; done; }
bad=0; ok() { if "${@:2}"; then echo "PASS $1"; else echo "FAIL $1"; bad=1; fi; }

adb root > /dev/null; sleep 3; adb wait-for-device
[ "$NET" = tcp ] && adb shell iptables -I OUTPUT -p udp --dport 7882 -j DROP # as in a network without UDP
for port in 4500 7880; do adb reverse tcp:$port tcp:$port > /dev/null; done
adb shell settings put global hide_error_dialogs 1 # of the slow launcher
adb logcat -G 16M; adb logcat -c; adb install -g calltest.apk
adb shell cmd deviceidle whitelist +$id > /dev/null
echo '── the app calls and is called'
adb shell am start -n $id/.MainActivity > /dev/null
until_ '^look' 120; sleep 1; shot call
adb shell input keyevent HOME; sleep 4
ok 'the service runs in the background' bash -c "adb shell dumpsys activity services $id | grep -q 'isForeground=true'"
adb shell cmd statusbar expand-notifications; sleep 1; shot notification; adb shell cmd statusbar collapse
adb shell am start -n $id/.MainActivity > /dev/null; sleep 1
post /mode '{"mode":"back"}'
until_ '^(done|FAILED)' 90
ok 'the service is gone after the call' bash -c "! adb shell dumpsys activity services $id | grep -q CallService"

echo '── rings while the app is closed, over the lock screen'
post /mode '{"mode":"wait"}'
adb shell input keyevent HOME; close
ok 'the app is closed' bash -c "! adb shell pidof $id"
adb shell input keyevent POWER; sleep 2
push '{"id":"c1","video":false,"by":"sara","user":"ali","key":"PUSHKEY","version":1,"seconds":45}'
sleep 4; shot ringing
tap Answer
ok 'answered' until_ '^incoming c1: connecting' 40
ok 'connected' until_ '^state connected' 1
sleep 2; for _ in $(seq 20); do [ "$(count '^state connected')" -ge 3 ] && break; sleep 1; done; shot answered
ok 'connected after the lock screen' [ "$(count '^state connected')" -ge 3 ]
ok 'the server heard it' grep -q 'server: accept c1 ali PUSHKEY' server.log
echo '── the user swipes the app away: the call ends for the others'
adb shell input keyevent 82; sleep 1
task=$(adb shell am stack list 2>/dev/null | tr -d '\r' | grep -oE "taskId=[0-9]+: $id/$id.MainActivity" | grep -oE '[0-9]+' | head -1)
adb shell am task remove "$task" 2>/dev/null || adb shell am stack remove "$task"
ok 'AmarWave hears that the user left' until_ 'server: leave c1 ali' 15

echo '── declined without opening the app'
adb shell input keyevent HOME; close
push '{"id":"c2","video":true,"by":"sara","user":"ali","key":"PUSHKEY","version":1,"seconds":45}'
sleep 3; shot heads-up; adb shell cmd statusbar expand-notifications; sleep 1
tap Decline; adb shell cmd statusbar collapse
ok 'declined' until_ 'server: reject c2 ali PUSHKEY' 15
push '{"id":"c3","video":false,"by":"sara","user":"ali","key":"PUSHKEY","version":1,"seconds":45}'; sleep 2
adb shell dumpsys notification | grep -c "pkg=$id" | sed 's/^/notifications while ringing: /'
push '{"id":"c3","over":true,"version":2}'; sleep 2
ok 'no notification is left' bash -c "! adb shell dumpsys notification --noredact | grep -q 'NotificationRecord.*pkg=$id.*amarwave-ring'"

echo '── asks the user for the microphone'
adb shell am force-stop $id; adb shell pm revoke $id android.permission.RECORD_AUDIO
post /mode '{"mode":"ask"}'
adb shell am start -n $id/.MainActivity > /dev/null
tap 'While using the app'
ok 'the user allowed it' until_ '^started, mode ask, allowed true' 20

cat server.log
for line in 'connected: connected, camera true, loudspeaker true' 'muted true' 'muted false' 'front camera false' 'camera false' \
  'after the background: connected, camera true' 'incoming x1: incoming' 'done'; do ok "$line" grep -qx "$line" server.log; done
adb shell dumpsys audio | grep -qi earpiece && ok 'the small speaker' grep -qx 'loudspeaker false' server.log
ok 'muted at once' bash -c "grep '^muted' server.log | head -2 | tr '\n' ' ' | grep -qx 'muted true muted false '"
ok 'pictures arrive, also after the background' [ "$(count '^pictures of sara: many')" = 2 ]
ok 'the calls really went this way' [ "$(grep 'selected ICE candidate pair' media.log | grep '"participant": "ali"' | grep -oE '"localProtocol": "[a-z]+"' | sort -u)" = "\"localProtocol\": \"${NET:-udp}\"" ]
ok 'no error' [ "$(count FAILED)" = 0 ]
adb logcat -d > phone.log; grep -E "E AndroidRuntime|FATAL|AmarWave|CallService|I flutter" phone.log | cut -c1-400 | tail -80
tail -5 sara.log; kill $(jobs -p) 2> /dev/null
[ $bad = 0 ] && echo ALL PASSED
exit $bad
