#!/usr/bin/env bash
# MusicTag 模擬器冒煙測試：安裝 APK、授權、掃描測試歌、進編輯、搜尋、設定頁，
# 每一步截圖＋UI 階層＋logcat 存進 emulator-report/，供人工看好不好用、缺什麼。
set -u
PKG="com.clarestelle.musictag"
REPORT="emulator-report"
mkdir -p "$REPORT"
SUMMARY="$REPORT/summary.txt"
: > "$SUMMARY"
FAIL=0
note() { echo "$*" | tee -a "$SUMMARY"; }

APK="$(ls ./*.apk 2>/dev/null | head -n 1)"
if [ -z "$APK" ]; then note "FAIL: 找不到 APK"; exit 1; fi
note "APK: $APK"

adb wait-for-device
note "裝置: $(adb shell getprop ro.product.model | tr -d '\r') / Android $(adb shell getprop ro.build.version.release | tr -d '\r') (API $(adb shell getprop ro.build.version.sdk | tr -d '\r'))"
adb shell settings put global window_animation_scale 0 >/dev/null 2>&1 || true
adb shell settings put global transition_animation_scale 0 >/dev/null 2>&1 || true
adb shell settings put global animator_duration_scale 0 >/dev/null 2>&1 || true

shot() { adb exec-out screencap -p > "$REPORT/$1.png" 2>/dev/null || true; }
dump_ui() {
  adb shell uiautomator dump /data/local/tmp/window_dump.xml >/dev/null 2>&1 || true
  adb pull /data/local/tmp/window_dump.xml "$REPORT/$1.xml" >/dev/null 2>&1 || true
}
# tap_text <文字> [bottom]：依 UI 階層找文字中心點點下去，精確匹配優先
tap_text() {
  local needle="$1" mode="${2:-first}"
  adb shell uiautomator dump /data/local/tmp/window_dump.xml >/dev/null 2>&1 || true
  adb pull /data/local/tmp/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || true
  local xy
  xy="$(NEEDLE="$needle" MODE="$mode" python3 - <<'PY'
import os, re, sys
import xml.etree.ElementTree as ET
needle = os.environ["NEEDLE"]; mode = os.environ["MODE"]
try:
    root = ET.parse("/tmp/window_dump.xml").getroot()
except Exception:
    sys.exit(1)
exact, partial = [], []
for n in root.iter("node"):
    text = n.get("text") or ""
    desc = n.get("content-desc") or ""
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
    if not m:
        continue
    x1, y1, x2, y2 = map(int, m.groups())
    cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
    if text == needle or desc == needle:
        exact.append((cx, cy))
    elif needle in text or needle in desc:
        partial.append((cx, cy))
cands = exact or partial
if not cands:
    sys.exit(1)
onscreen = [p for p in cands if 0 <= p[1] <= 2400]
if not onscreen:
    sys.exit(1)
pick = max(onscreen, key=lambda p: p[1]) if mode == "bottom" else onscreen[0]
print(pick[0], pick[1])
PY
)" || return 1
  note "點按「$needle」@ $xy"
  adb shell input tap $xy
  return 0
}
print_ui_texts() {
  adb shell uiautomator dump /data/local/tmp/window_dump.xml >/dev/null 2>&1 || true
  adb pull /data/local/tmp/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || true
  note "畫面文字[$1]: $(python3 - <<'PY' 2>/dev/null
import xml.etree.ElementTree as ET
try:
    root = ET.parse("/tmp/window_dump.xml").getroot()
    texts = []
    for n in root.iter("node"):
        t = (n.get("text") or "").strip()
        if t and t not in texts:
            texts.append(t)
    print(" | ".join(texts[:40]) if texts else "(空)")
except Exception as e:
    print(f"(dump 解析失敗: {e})")
PY
)"
}
ui_contains() {
  adb shell uiautomator dump /data/local/tmp/window_dump.xml >/dev/null 2>&1 || true
  adb pull /data/local/tmp/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || true
  grep -q "$1" /tmp/window_dump.xml
}

# 模擬器 Pixel Launcher 偶爾 ANR 跳窗擋畫面，先點 Wait 並重開 App
handle_anr() {
  for _ in 1 2 3 4 5; do
    if ui_contains "isn't responding"; then
      note "WARN: 系統跳 ANR 窗，關掉它後重開 App"
      tap_text "Close app" || tap_text "Wait" || true
      sleep 3
      adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
      sleep 4
    else
      break
    fi
  done
}

# 放入測試歌曲並觸發媒體掃描
adb shell mkdir -p /sdcard/Music/MusicTagTest
for f in test-songs/*.mp3; do
  [ -e "$f" ] || continue
  adb push "$f" /sdcard/Music/MusicTagTest/ >/dev/null
  adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
    -d "file:///sdcard/Music/MusicTagTest/$(basename "$f")" >/dev/null 2>&1 || true
done
for f in test-songs/*.mp3; do
  [ -e "$f" ] || continue
  adb shell content call --uri content://media/ --method scan_file \
    --arg "/sdcard/Music/MusicTagTest/$(basename "$f")" 2>&1 | head -n 2 || true
done
adb shell content call --uri content://media/ --method scan_volume \
  --arg external_primary 2>&1 | head -n 2 || true
for i in $(seq 1 12); do
  Q="$(adb shell content query --uri content://media/external/audio/media \
    --projection title:duration:is_music 2>/dev/null | tr -d '\r')"
  echo "MediaStore 查詢[$i]: $Q" | head -c 600; echo
  case "$Q" in *晴天*) break;; esac
  sleep 5
done

note "安裝 APK…"
if ! adb install -r "$APK" | tee -a "$SUMMARY" | grep -q Success; then
  note "FAIL: APK 安裝失敗"; exit 1
fi
adb shell am force-stop "$PKG" || true
adb shell pm clear "$PKG" >/dev/null 2>&1 || true
for i in $(seq 1 30); do
  [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 5
done
adb logcat -c || true
adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher >/dev/null 2>&1 || true
adb shell am start -n "$PKG/.MainActivity" >/dev/null
sleep 4
handle_anr
shot 01-first-launch; dump_ui 01-first-launch; print_ui_texts first-launch

if ui_contains "Allow"; then
  note "首次開啟有跳音樂權限窗"
  tap_text "Allow" || tap_text "允許" || true
  sleep 4
else
  note "WARN: 首次開啟沒看到權限窗，改用 adb 直接授權繼續測後面流程"
  adb shell pm grant "$PKG" android.permission.READ_MEDIA_AUDIO || true
  adb shell am force-stop "$PKG" || true
  adb shell am start -n "$PKG/.MainActivity" >/dev/null
  sleep 4
  handle_anr
  tap_text "掃描" || true
  sleep 5
fi
shot 02-songs; dump_ui 02-songs; print_ui_texts songs

if ! ui_contains "晴天"; then
  note "列表還沒看到測試歌，按一次掃描"
  tap_text "掃描" || true
  sleep 5
  shot 02b-songs-after-scan; dump_ui 02b-songs-after-scan
fi
if ui_contains "晴天"; then
  note "PASS: 掃描列表看得到測試歌"
else
  note "FAIL: 掃描列表看不到測試歌（權限或 MediaStore 掃描問題）"; FAIL=1
fi

if tap_text "晴天"; then
  sleep 3
  shot 03-edit; dump_ui 03-edit
  if ui_contains "寫回原檔案"; then note "PASS: 點歌進編輯頁"; else note "FAIL: 點歌沒進編輯頁"; FAIL=1; fi
  if tap_text "多源搜尋"; then
    note "搜尋中，等網路結果…"
    sleep 20
    shot 04-search; dump_ui 04-search
    print_ui_texts search
    if ui_contains "搜尋完成"; then note "PASS: 多源搜尋有結果"; else note "FAIL: 多源搜尋沒完成/沒結果"; FAIL=1; fi
    adb shell input swipe 540 1800 540 700 400; sleep 2
    shot 05-search-scrolled; dump_ui 05-search-scrolled
    adb shell input swipe 540 1900 540 600 400; sleep 1
    adb shell input swipe 540 1900 540 600 400; sleep 2
    if tap_text "寫回原檔案"; then
      sleep 4
      print_ui_texts writeback-consent
      tap_text "Allow" || true
      sleep 5
      adb shell input swipe 540 700 540 1900 400; sleep 1
      adb shell input swipe 540 700 540 1900 400; sleep 2
      shot 05b-writeback; dump_ui 05b-writeback; print_ui_texts writeback
      if ui_contains "標籤寫回原檔案完成"; then note "PASS: 標籤寫回原檔案"; else note "FAIL: 標籤沒寫回原檔案"; FAIL=1; fi
      note "歌詞資料夾: $(adb shell ls /sdcard/Download/MusicTagLyrics/ 2>&1 | tr -d '\r' | tr '\n' ' ')"
      note "歌詞檔頭: $(adb shell head -n 8 /sdcard/Download/MusicTagLyrics/qingtian.lrc 2>&1 | tr -d '\r' | tr '\n' '|')"
      if adb shell ls /sdcard/Download/MusicTagLyrics/qingtian.lrc >/dev/null 2>&1; then
        note "PASS: 歌詞 .lrc 與歌曲檔名同名 (qingtian.lrc)"
      else
        note "FAIL: 找不到 qingtian.lrc（歌詞同名/保存問題）"; FAIL=1
      fi
    else
      note "FAIL: 找不到寫回原檔案按鈕"; FAIL=1
    fi
  else
    note "FAIL: 找不到多源搜尋按鈕"; FAIL=1
  fi
else
  note "FAIL: 點不到測試歌"; FAIL=1
fi

if tap_text "設定" bottom; then
  sleep 2
  shot 06-settings; dump_ui 06-settings
  note "PASS: 進設定頁"
else
  note "FAIL: 點不到設定頁籤"; FAIL=1
fi
if tap_text "歌曲" bottom; then
  sleep 2
  shot 07-back-to-songs; dump_ui 07-back-to-songs
  if ui_contains "保存設定"; then
    note "FAIL: 回歌曲頁後設定卡還留著（頁籤切換沒藏好）"; FAIL=1
  else
    note "PASS: 回歌曲頁乾淨"
  fi
fi

# 分組檢視＋批次歌詞/標籤分開跑
if tap_text "分組"; then
  sleep 2
  shot 08-group; dump_ui 08-group; print_ui_texts group
  if ui_contains "葉惠美"; then note "PASS: 專輯分組看得到葉惠美"; else note "FAIL: 分組檢視異常"; FAIL=1; fi
  tap_text "掃描" || true; sleep 4
fi
if tap_text "批次匹配歌詞"; then
  for i in $(seq 1 24); do ui_contains "歌詞批次完成" && break; sleep 5; done
  shot 09-batch-lyrics; dump_ui 09-batch-lyrics; print_ui_texts batch-lyrics
  if ui_contains "歌詞批次完成"; then note "PASS: 批次匹配歌詞完成"; else note "FAIL: 批次匹配歌詞沒完成"; FAIL=1; fi
else
  note "FAIL: 找不到批次匹配歌詞按鈕"; FAIL=1
fi
if tap_text "批次匹配標籤"; then
  sleep 4
  print_ui_texts batch-consent
  tap_text "Allow" || true
  for i in $(seq 1 24); do ui_contains "批次完成" && break; sleep 5; done
  shot 10-batch-tags; dump_ui 10-batch-tags; print_ui_texts batch-tags
  if ui_contains "批次完成"; then note "PASS: 批次匹配標籤完成"; else note "FAIL: 批次匹配標籤沒完成"; FAIL=1; fi
else
  note "FAIL: 找不到批次匹配標籤按鈕"; FAIL=1
fi

adb logcat -d > "$REPORT/logcat.txt" 2>/dev/null || true
if grep -q "FATAL EXCEPTION" "$REPORT/logcat.txt"; then
  note "FAIL: logcat 有 FATAL EXCEPTION"; FAIL=1
  grep -A 18 "FATAL EXCEPTION" "$REPORT/logcat.txt" | head -40 | while IFS= read -r l; do echo "崩潰日誌: $l"; done
fi
PID="$(adb shell pidof "$PKG" | tr -d '\r')"
if [ -n "$PID" ]; then note "PASS: App 還活著 (pid $PID)"; else note "FAIL: App 已不在前景/崩潰"; FAIL=1; fi
note "結果: $([ "$FAIL" -eq 0 ] && echo PASS || echo FAIL)"
exit "$FAIL"
