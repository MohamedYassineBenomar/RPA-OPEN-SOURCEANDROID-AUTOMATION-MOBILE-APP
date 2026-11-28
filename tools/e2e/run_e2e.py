#!/usr/bin/env python3
"""End-to-end check of a built APK on a connected emulator or device.

Drives the real UI over adb: grants the permissions, presses Start, opens the floating console,
types scripts into it and presses Run, then checks through logcat that a script can draw on the
screen, read pixels, click and read text, and that Stop works.

    python3 tools/e2e/run_e2e.py path/to/app.apk

Screenshots are written to $E2E_OUT (default: e2e-out). Exit status is non-zero on any failure.
"""
import base64
import html
import os
import re
import shlex
import subprocess
import sys
import time

PKG = "com.rpa.console"
OUT = os.environ.get("E2E_OUT", "e2e-out")
FAILURES = []


def adb(*args, timeout=180):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    return r.stdout.decode("utf-8", "replace") + r.stderr.decode("utf-8", "replace")


def sh(cmd, timeout=180):
    return adb("shell", cmd, timeout=timeout)


def log(msg):
    print(f"[e2e {time.strftime('%H:%M:%S')}] {msg}", flush=True)


def check(name, ok, detail=""):
    log(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail else ""))
    if not ok:
        FAILURES.append(name)
    return ok


def screenshot(name):
    os.makedirs(OUT, exist_ok=True)
    path = os.path.join(OUT, name + ".png")
    r = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60)
    with open(path, "wb") as f:
        f.write(r.stdout)
    return path


def thumbnail(path, name, width=300):
    """Prints a small JPEG of a screenshot as base64 so it can be read straight from the job log."""
    if os.environ.get("E2E_THUMBS", "1") != "1":
        return
    try:
        from PIL import Image
        import io
        img = Image.open(path).convert("RGB")
        img = img.resize((width, int(img.height * width / img.width)))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=38)
        data = base64.b64encode(buf.getvalue()).decode()
        for i in range(0, len(data), 3000):
            print(f"THUMB|{name}|{i // 3000:03d}|{data[i:i + 3000]}", flush=True)
        print(f"THUMB|{name}|END", flush=True)
    except Exception as e:  # thumbnails are a convenience only
        log(f"thumbnail skipped: {e}")


def pixel(path, x, y):
    from PIL import Image
    return Image.open(path).convert("RGB").getpixel((x, y))


def tap(x, y):
    sh(f"input tap {int(x)} {int(y)}")


def ui_dump():
    """Accessibility tree of the focused window (note: this briefly suspends accessibility services)."""
    for _ in range(4):
        sh("uiautomator dump /sdcard/e2e-ui.xml")
        xml = sh("cat /sdcard/e2e-ui.xml")
        if "<hierarchy" in xml:
            return xml
        time.sleep(1.5)
    return ""


def node(xml, rid=None, text_re=None):
    """Returns (attrs, centre) of the first node matching a resource id or a text pattern."""
    for m in re.finditer(r"<node ([^>]*?)/?>", xml):
        attrs = dict(re.findall(r'([\w:-]+)="([^"]*)"', m.group(1)))
        if rid is not None and attrs.get("resource-id") != f"{PKG}:id/{rid}":
            continue
        if text_re is not None and not re.search(text_re, html.unescape(attrs.get("text", "")), re.I):
            continue
        b = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", attrs.get("bounds", ""))
        if not b:
            continue
        x1, y1, x2, y2 = map(int, b.groups())
        return attrs, ((x1 + x2) // 2, (y1 + y2) // 2), (x1, y1, x2, y2)
    return None


def overlay_windows():
    """Frames of this app's overlay windows, from the window manager: [(x1, y1, x2, y2), ...]."""
    dump = sh("dumpsys window windows")
    frames = []
    for block in re.split(r"\n\s*Window #\d+ ", dump):
        if f"package={PKG}" not in block or "ty=APPLICATION_OVERLAY" not in block:
            continue
        m = re.search(r"(?:\bframe|mFrame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", block)
        if m:
            frames.append(tuple(map(int, m.groups())))
    return frames


def find_bubble():
    for f in overlay_windows():
        w, h = f[2] - f[0], f[3] - f[1]
        if w == h and 0 < w < 400:
            return f
    return None


def find_console():
    best = None
    for f in overlay_windows():
        w, h = f[2] - f[0], f[3] - f[1]
        if w > 500 and h > 500 and (best is None or w * h > (best[2] - best[0]) * (best[3] - best[1])):
            best = f
    return best


def centre(f):
    return (f[0] + f[2]) // 2, (f[1] + f[3]) // 2


def wait_for(fn, seconds, every=0.5):
    end = time.time() + seconds
    while time.time() < end:
        v = fn()
        if v:
            return v
        time.sleep(every)
    return fn()


def script_log():
    return adb("logcat", "-d", "-v", "raw", "-s", "RpaScript:I")


def touch_service_bound():
    d = sh("dumpsys accessibility")
    m = re.search(r"Bound services:\{([^\n]*)", d)
    return bool(m and ("RPA Console" in m.group(1) or PKG in m.group(1)))


def type_text(text):
    """Types ASCII text into the focused field. `input text` turns %s into a space."""
    assert all(32 <= ord(c) < 127 for c in text) and "%" not in text, "ASCII without % only"
    for i in range(0, len(text), 100):
        chunk = text[i:i + 100].replace(" ", "%s")
        sh("input text " + shlex.quote(chunk))


class Console:
    """Coordinates of the console's controls, learned once from the accessibility tree."""

    def __init__(self):
        self.pos = {}

    def learn(self):
        xml = ui_dump()
        for rid in ("editor", "btnRun", "btnStop", "btnPaste", "btnClear", "btnTab", "btnExit", "status"):
            n = node(xml, rid=rid)
            if n:
                self.pos[rid] = n[1]
        return xml

    def editor_text(self):
        n = node(ui_dump(), rid="editor")
        return html.unescape(n[0].get("text", "")) if n else None

    def tap(self, rid):
        tap(*self.pos[rid])


def open_console(bubble):
    if find_console():
        return True
    tap(*centre(bubble))
    return bool(wait_for(find_console, 6))


def close_console(bubble):
    if find_console():
        tap(*centre(bubble))
        wait_for(lambda: not find_console(), 6)


def enter_script(con, text):
    """Replaces the editor content with [text]; returns True when the editor shows exactly that."""
    for attempt in range(3):
        if "editor" not in con.pos:
            con.learn()
        current = con.editor_text()
        if current is None:
            # The log tab is showing; switch back to the script tab.
            con.tap("btnTab")
            time.sleep(1)
            con.learn()
            current = con.editor_text()
        if current and current != "Paste your script here, then press Run":
            con.tap("btnClear")
            time.sleep(0.7)
        con.tap("editor")
        time.sleep(1)
        type_text(text)
        time.sleep(1)
        got = con.editor_text()
        if got == text:
            return True
        log(f"typed text differs (attempt {attempt + 1}): got {got!r}")
        # After an Undo-able clear the button says Undo for a few seconds; wait it out.
        time.sleep(7)
    return False


def run_and_wait(con, marker, seconds):
    """Presses Run and waits until [marker] or an error line shows up in the script log."""
    adb("logcat", "-c")
    # ui_dump() suspended the touch service for a moment; let it reconnect before running.
    wait_for(touch_service_bound, 15)
    time.sleep(1.5)
    con.tap("btnRun")
    return wait_for(lambda: (marker in script_log() or "✗" in script_log()) and script_log(), seconds)


MAIN_SCRIPT = (
    'var t=OnScreenText(200,700);t.setTextSize(30);t.setText("HELLO 42");'
    't.setTextColor(Color("#000000"));t.setBackgroundColor(Color("#FF8000"));t.clickable(true);t.show();'
    'wait(2500);'
    'print("SIZE:"+Env.deviceW()+"x"+Env.deviceH());'
    'var c=Color.get(Point(204,704));print("BG:"+c.red()+","+c.green()+","+c.blue());'
    'var a=Color.getAll([Point(204,704),Point(-5,3),Point(205,705)]);print("ALL:"+a.size+","+(a[1]==null)+","+a[2].green());'
    'print("PRE:"+t.getClickState());click(Point(214,712),CParam(1,60,0,400));print("CLICK:"+t.getClickState());'
    'print("OCR:"+Region(180,680,520,170).readAsString());'
    'print("NUM:"+Region(180,680,520,170).readAsNumber(TParam.whitelist("0123456789"),-1));'
    'Cache.screen();var d=Color.get(Point(204,704));Cache.screenOff();print("CACHE:"+d.green());'
    't.setText("BYE");t.setBackgroundColor(Color("#00C000"));t.show();wait(1200);'
    'var e=Color.get(Point(204,704));print("BG2:"+e.red()+","+e.green()+","+e.blue());'
    'wait(1500);print("DONE");'
)
LOOP_SCRIPT = 'var k=0;while(true){k=k+1;print("TICK"+k);wait(300);}'
BAD_SCRIPT = 'var x=(1+;'


def main():
    apk = sys.argv[1]
    os.makedirs(OUT, exist_ok=True)
    adb("wait-for-device")
    log("device: " + sh("getprop ro.build.version.release").strip() + " (API " +
        sh("getprop ro.build.version.sdk").strip() + "), " + sh("wm size").strip() + ", " + sh("wm density").strip())

    log(adb("install", "-r", "-g", apk, timeout=300).strip())
    sh(f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
    sh(f"appops set {PKG} PROJECT_MEDIA allow")
    sh(f"settings put secure enabled_accessibility_services {PKG}/{PKG}.TouchService")
    sh("settings put secure accessibility_enabled 1")
    sh("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    adb("logcat", "-c")

    log(sh(f"am start -W -n {PKG}/.MainActivity").strip().replace("\n", " | "))
    time.sleep(2.5)
    check("touch service is bound", bool(wait_for(touch_service_bound, 20)))
    thumbnail(screenshot("01-main"), "main")

    xml = ui_dump()
    play = node(xml, rid="playButton")
    if not play:
        sh("input swipe 540 1700 540 700 300")
        time.sleep(1)
        xml = ui_dump()
        play = node(xml, rid="playButton")
    if not check("main screen shows the Start button", play is not None):
        return
    for rid in ("overlayState", "touchState"):
        n = node(xml, rid=rid)
        check(f"main screen reports {rid} as On", bool(n and n[0].get("text") == "On"), n[0].get("text") if n else "missing")
    tap(*play[1])

    # The screen-sharing consent is pre-approved through appops; if a dialog shows anyway, accept it.
    bubble = None
    for _ in range(12):
        time.sleep(1.5)
        bubble = find_bubble()
        if bubble:
            break
        focus = sh("dumpsys window | grep -E 'mCurrentFocus'")
        if "MediaProjection" in focus or "systemui" in focus.lower():
            d = ui_dump()
            btn = node(d, text_re=r"^(start now|start|share screen|share|allow|next)$")
            log(f"consent dialog showing ({focus.strip()}); pressing {btn[0].get('text') if btn else 'nothing found'}")
            if btn:
                tap(*btn[1])
    if not check("floating icon appears after Start", bubble is not None, str(overlay_windows())):
        thumbnail(screenshot("02-no-bubble"), "no-bubble")
        return
    log(f"icon at {bubble}")
    time.sleep(1.5)
    thumbnail(screenshot("02-bubble"), "bubble")

    con = Console()
    if not check("tapping the icon opens the console", open_console(bubble), str(overlay_windows())):
        thumbnail(screenshot("03-no-console"), "no-console")
        return
    con.learn()
    check("console shows editor and Run/Stop", all(k in con.pos for k in ("editor", "btnRun", "btnStop", "btnClear", "btnTab")), str(con.pos))
    thumbnail(screenshot("03-console"), "console")

    close_console(bubble)
    check("tapping the icon again closes the console", find_console() is None)
    open_console(bubble)

    # --- a script that draws, reads pixels, clicks and reads text ---------------------------------
    size = re.search(r"(\d+)x(\d+)", sh("wm size"))
    if check("main script typed into the editor", enter_script(con, MAIN_SCRIPT)):
        thumbnail(screenshot("04-script-typed"), "typed")
        adb("logcat", "-c")
        wait_for(touch_service_bound, 15)
        time.sleep(1.5)
        con.tap("btnRun")
        time.sleep(2.0)
        shot = screenshot("05-running")
        thumbnail(shot, "running")
        check("console folds away when the script starts", find_console() is None)
        try:
            check("on-screen text is drawn where the script asked", pixel(shot, 204, 704) == (255, 128, 0), str(pixel(shot, 204, 704)))
        except Exception as e:
            check("on-screen text is drawn where the script asked", False, repr(e))
        out = wait_for(lambda: ("DONE" in script_log() or "✗" in script_log()) and script_log(), 60) or script_log()
        log("script log:\n" + out)
        check("script ran to the end", "DONE" in out)
        check("screen size", f"SIZE:{size.group(1)}x{size.group(2)}" in out)
        check("pixel colour read back exactly", "BG:255,128,0" in out)
        check("getAll handles on- and off-screen points", "ALL:3,true,128" in out)
        check("no click before clicking", "PRE:0" in out)
        check("click() reaches the screen", "CLICK:1" in out)
        ocr = re.search(r"OCR:(.*)", out)
        check("text recognition reads the label", bool(ocr and "HELLO" in ocr.group(1).upper() and "42" in ocr.group(1)), ocr.group(1) if ocr else "none")
        check("readAsNumber with a digit whitelist", "NUM:42" in out)
        check("Cache.screen() reads work", "CACHE:128" in out)
        check("updating the on-screen text changes the screen", "BG2:0,192,0" in out)
        check("script reported as finished", "✓" in out)
    time.sleep(1.5)

    # --- Stop button ------------------------------------------------------------------------------
    open_console(bubble)
    time.sleep(1)
    if check("loop script typed into the editor", enter_script(con, LOOP_SCRIPT)):
        out = run_and_wait(con, "TICK3", 20) or script_log()
        check("endless script is running", "TICK3" in out)
        open_console(bubble)
        time.sleep(1)
        thumbnail(screenshot("06-running-console"), "running-console")
        con.tap("btnStop")
        out = wait_for(lambda: "■" in script_log() and script_log(), 10) or script_log()
        check("Stop button stops the script", "■" in out, out[-200:])
        ticks = len(re.findall(r"TICK", script_log()))
        time.sleep(1.5)
        check("no output after Stop", len(re.findall(r"TICK", script_log())) == ticks)
        close_console(bubble)

        # --- holding the icon ---------------------------------------------------------------------
        open_console(bubble)
        time.sleep(1)
        out = run_and_wait(con, "TICK3", 20) or script_log()
        check("endless script is running again", "TICK3" in out)
        bx, by = centre(bubble)
        sh(f"input swipe {bx} {by} {bx} {by} 1300")
        out = wait_for(lambda: "■" in script_log() and script_log(), 10) or script_log()
        check("holding the icon stops the script", "■" in out, out[-200:])

    # --- a script with a mistake ------------------------------------------------------------------
    close_console(bubble)
    open_console(bubble)
    time.sleep(1)
    if check("broken script typed into the editor", enter_script(con, BAD_SCRIPT)):
        out = run_and_wait(con, "DONE", 15) or script_log()
        check("syntax error is reported with its position", "✗" in out and "line 1" in out, out[-300:])
        time.sleep(1.5)
        check("console stays open to show the error", find_console() is not None)
        thumbnail(screenshot("07-error"), "error")

    crashes = adb("logcat", "-d", "-b", "crash")
    check("app did not crash", PKG not in crashes, crashes[-1500:])
    sh(f"am force-stop {PKG}")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # report driver problems as a failure with context
        import traceback
        traceback.print_exc()
        FAILURES.append(f"driver error: {e}")
    finally:
        try:
            print("----- app log -----")
            print(adb("logcat", "-d", "-v", "time", "-s", "RpaScript:V", "RpaConsole:V", "RpaCapture:V",
                      "RpaOverlay:V", "RpaOcr:V", "RpaUi:V", "RpaHost:V", "AndroidRuntime:E")[-6000:])
        except Exception:
            pass
    if FAILURES:
        print(f"\nE2E FAILED: {len(FAILURES)} check(s): " + "; ".join(FAILURES))
        sys.exit(1)
    print("\nE2E PASSED")
