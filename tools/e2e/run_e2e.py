#!/usr/bin/env python3
"""End-to-end check of a built APK on a connected emulator or device.

Drives the real UI over adb: grants the permissions, presses Start, opens the floating console,
loads scripts into it (typed, and shared from "another app") and presses Run, then checks through
logcat that a script can draw on the screen, read pixels, click and read text, and that Stop works.
Finally it saves scripts in a project, runs them from the console's projects picker, saves a new
version from the editor, and checks the in-app Projects screens.

    python3 tools/e2e/run_e2e.py path/to/app.apk

Screenshots are written to $E2E_OUT (default: e2e-out); set E2E_THUMBS=1 to also print small
copies into the log. Exit status is non-zero on any failure.
"""
import difflib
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


def thumbnail(path, name, width=240, crop=None, force=False):
    """Prints a small JPEG of a screenshot as base64 so it can be read straight from the job log."""
    if os.environ.get("E2E_THUMBS", "0") != "1" and not force:
        return
    try:
        from PIL import Image
        import io
        img = Image.open(path).convert("RGB")
        if crop:
            img = img.crop(crop)
        img = img.resize((width, int(img.height * width / img.width)))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=30)
        data = base64.b64encode(buf.getvalue()).decode()
        for i in range(0, len(data), 3000):
            print(f"THUMB|{name}|{i // 3000:03d}|{data[i:i + 3000]}", flush=True)
        print(f"THUMB|{name}|END", flush=True)
    except Exception as e:  # thumbnails are a convenience only
        log(f"thumbnail skipped: {e}")


def pixel(path, x, y):
    from PIL import Image
    return Image.open(path).convert("RGB").getpixel((x, y))


def choose_in_file_picker(name):
    """In Android's file picker, taps the file [name] (opening the Downloads folder when it is not
    shown at first). True when it was tapped."""
    def find():
        return node(ui_dump(), text_re="^" + re.escape(name) + "$")

    found = wait_for(find, 6, every=1)
    if not found:
        roots = node(ui_dump(), desc_re=r"^Show roots$")
        if roots:
            tap(*roots[1])
            time.sleep(1.5)
        downloads = node(ui_dump(), text_re=r"^Downloads?$")
        if downloads:
            tap(*downloads[1])
            time.sleep(2)
        found = wait_for(find, 8, every=1)
    if not found:
        shown = [html.unescape(t) for t in re.findall(r'(?:text|content-desc)="([^"]+)"', ui_dump())]
        log(f"file picker does not show {name}: {shown[:30]}")
        return False
    tap(*found[1])
    return True


def picture_size(path):
    """(width, height) of a picture file, or None."""
    if not path:
        return None
    try:
        from PIL import Image
        with Image.open(path) as im:
            im.load()
            return im.size
    except Exception:
        return None


def pull_picture(where, name):
    """Copies a picture a script saved ("Pictures/...") from the phone once it is fully written; its local path or None."""
    if not where:
        return None
    local = os.path.join(OUT, name)

    def get():
        r = subprocess.run(["adb", "exec-out", "cat", "/sdcard/" + where.strip()], capture_output=True, timeout=60)
        if not r.stdout.startswith(b"\x89PNG"):
            return None
        with open(local, "wb") as f:
            f.write(r.stdout)
        return local if picture_size(local) else None

    got = wait_for(get, 20)
    if not got:
        log(f"picture {where} not found: " + sh("ls -la '/sdcard/Pictures/RPA Console/Screenshots/'")[-600:])
    return got


def tap(x, y):
    sh(f"input tap {int(x)} {int(y)}")


# The permission that lets the app switch Touch control back on by itself (given once with adb).
WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS"

# Whether Touch control should be on. The app only lets a script run, and only starts the console,
# while Touch control is really working, so after every dump (which suspends it) wait for it again.
TOUCH_EXPECTED = [False]


def ui_dump():
    """Accessibility tree of the focused window (note: this briefly suspends accessibility services)."""
    try:
        for _ in range(4):
            sh("rm -f /sdcard/e2e-ui.xml")
            out = sh("uiautomator dump /sdcard/e2e-ui.xml")
            xml = sh("cat /sdcard/e2e-ui.xml")
            if "<hierarchy" in xml:
                return xml
            log("ui dump failed: " + out.strip()[:200])
            time.sleep(1.5)
        return ""
    finally:
        if TOUCH_EXPECTED[0] and not wait_for(touch_service_bound, 10, every=0.25):
            log("touch service did not reconnect after a ui dump")


def node(xml, rid=None, text_re=None, desc_re=None):
    """Returns (attrs, centre) of the first node matching a resource id, a text or a description.

    [rid] is an id of this app ("btnRun") or a full one ("android:id/button1")."""
    full_rid = None if rid is None else (rid if ":id/" in rid else f"{PKG}:id/{rid}")
    for m in re.finditer(r"<node ([^>]*?)/?>", xml):
        # (A value with double quotes in it is written between single ones.)
        attrs = {k: a or b for k, a, b in re.findall(r"""([\w:-]+)=(?:"([^"]*)"|'([^']*)')""", m.group(1))}
        if full_rid is not None and attrs.get("resource-id") != full_rid:
            continue
        if text_re is not None and not re.search(text_re, html.unescape(attrs.get("text", "")), re.I):
            continue
        if desc_re is not None and not re.search(desc_re, html.unescape(attrs.get("content-desc", "")), re.I):
            continue
        b = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", attrs.get("bounds", ""))
        if not b:
            continue
        x1, y1, x2, y2 = map(int, b.groups())
        return attrs, ((x1 + x2) // 2, (y1 + y2) // 2), (x1, y1, x2, y2)
    return None


def overlay_windows(lock=False):
    """Frames of this app's overlay windows, from the window manager: [(x1, y1, x2, y2), ...].

    The touch lock (a clear window over the whole screen while a script runs) is left out, or with
    [lock] is the only one returned."""
    dump = sh("dumpsys window windows")
    frames = []
    for block in re.split(r"\n\s*Window #\d+ ", dump):
        if f"package={PKG}" not in block or "ty=APPLICATION_OVERLAY" not in block:
            continue
        if ("touch lock" in block.split("\n", 1)[0]) != lock:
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


def find_lock():
    frames = overlay_windows(lock=True)
    return frames[0] if frames else None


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
    """Types ASCII text into the focused field. `input text` turns %s into a space.

    The first key goes alone: it can arrive while the keyboard is still connecting to the field, and
    keys sent right behind it could then land before it ("print" typed as "rpint")."""
    assert all(32 <= ord(c) < 127 for c in text) and "%" not in text, "ASCII without % only"
    if not text:
        return
    sh("input text " + shlex.quote(text[0].replace(" ", "%s")))
    time.sleep(0.8)
    rest = text[1:]
    for i in range(0, len(rest), 100):
        chunk = rest[i:i + 100].replace(" ", "%s")
        sh("input text " + shlex.quote(chunk))


class Console:
    """Coordinates of the console's controls, learned once from the accessibility tree."""

    def __init__(self):
        self.pos = {}
        self.box = {}

    def learn(self):
        xml = ui_dump()
        for rid in ("editor", "btnRun", "btnStop", "btnPaste", "btnClear", "btnTab", "btnExit", "status",
                    "btnLibrary", "scriptTitle", "btnLock", "btnFind", "btnSave", "btnTop", "btnBottom"):
            n = node(xml, rid=rid)
            if n:
                self.pos[rid] = n[1]
                self.box[rid] = n[2]
        return xml

    def editor_text(self):
        n = node(ui_dump(), rid="editor")
        return html.unescape(n[0].get("text", "")) if n else None

    def tap(self, rid):
        tap(*self.pos[rid])


def open_console(bubble=None):
    """Taps the floating icon (wherever it currently is) unless the console is already open."""
    if find_console():
        return True
    icon = find_bubble()
    if not icon:
        return False
    tap(*centre(icon))
    return bool(wait_for(find_console, 6))


def close_console(bubble=None):
    if find_console():
        icon = find_bubble()
        if icon:
            tap(*centre(icon))
        wait_for(lambda: not find_console(), 6)


def main_screen():
    """Brings the app's main screen to the front and returns its accessibility tree."""
    xml = ""
    for attempt in range(5):
        sh(f"am start -W -n {PKG}/.MainActivity")
        time.sleep(1.5)
        xml = ui_dump()
        if node(xml, rid="playButton"):
            return xml
        if node(xml, rid="overlayState"):
            # Right screen, but the Start button is below the fold.
            sh("input swipe 540 1700 540 700 300")
            time.sleep(1)
            xml = ui_dump()
            if node(xml, rid="playButton"):
                return xml
        if f'resource-id="{PKG}:id/' in xml and not node(xml, rid="overlayState"):
            # Right screen, scrolled further down (e.g. at the recording card): back to the top.
            for _ in range(4):
                sh("input swipe 540 700 540 1900 200")
                time.sleep(0.5)
            time.sleep(1)
            xml = ui_dump()
            if node(xml, rid="playButton"):
                return xml
        shown = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', xml)][:10]
        log(f"main screen is not in front (attempt {attempt + 1}); focus: {focus_info()}; showing: {shown}")
        # A slow emulator sometimes puts up an "isn't responding" dialog. For another app (often the
        # launcher) close it, which restarts it; waiting would only bring the dialog back. For this
        # app, wait.
        frozen = next((t for t in shown if re.search(r"isn.t responding", t, re.I)), None)
        if frozen and "RPA Console" not in frozen:
            button = node(xml, text_re=r"^close app$")
            log(f"closing an app that is not responding: {frozen}")
        else:
            button = node(xml, text_re=r"^(wait|ok|got it|close)$")
        if button:
            tap(*button[1])
        else:
            sh("input keyevent KEYCODE_BACK")
        time.sleep(3)
    return xml


def main_find(rid):
    """Brings the main screen to the front and scrolls until [rid] shows; returns its node or None."""
    xml = main_screen()
    for _ in range(5):
        n = node(xml, rid=rid)
        if n:
            return n
        sh("input swipe 540 1800 540 800 300")
        time.sleep(1)
        xml = ui_dump()
    return None


def without_last_anr(dump):
    """`dumpsys window` without what the window manager keeps of the last "not responding" case: that
    part repeats the windows and the focus of that moment."""
    start = dump.find("WINDOW MANAGER LAST ANR")
    if start < 0:
        return dump
    # After "Last ANR continued" it holds the displays' state of that moment under a heading of its
    # own; the part ends at the heading after that one.
    cont = dump.find("Last ANR continued", start)
    inner = dump.find("\nWINDOW MANAGER ", cont) if cont >= 0 else -1
    end = dump.find("\nWINDOW MANAGER ", (inner if inner >= 0 else start) + 1)
    # The policy's state is what comes after it.
    policy = dump.find("\nWINDOW MANAGER POLICY STATE", start)
    if policy >= 0:
        end = policy
    return dump[:start] + (dump[end:] if end >= 0 else "")


def focus_info():
    dump = without_last_anr(sh("dumpsys window"))
    return " | ".join(l.strip() for l in dump.splitlines() if re.search(r"mCurrentFocus|mFocusedApp", l))


def uncover_app():
    """Closes the console if it is open over the app, where it would get the taps meant for the app: a
    run that is over almost at once brings it back a while later. True if it was."""
    if not find_console():
        return False
    log(f"the console is open over the app: closing it; windows: {overlay_windows()}")
    for _ in range(3):
        close_console()
        time.sleep(1)
        if not find_console():
            return True
    return True


def share_script(text):
    """Sends [text] to the app the way "Share" from another app does, and accepts it there."""
    assert all(32 <= ord(c) < 127 for c in text), "ASCII only"
    out = sh(f"am start -W -n {PKG}/.MainActivity -a android.intent.action.SEND -t text/plain "
             f"--es android.intent.extra.TEXT {shlex.quote(text)}")
    if "Error" in out:
        log("share failed: " + out.strip()[:300])
        return False
    time.sleep(1.5)
    load = None
    for _ in range(4):
        xml = ui_dump()
        load = node(xml, rid="importLoadButton")
        if load:
            break
        shown = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', xml)][:8]
        log(f"no 'Load into console' button yet; focus: {focus_info()}; showing: {shown}")
        if node(xml, rid="btnRun"):
            # The floating console is open in front of the app: Back closes it.
            sh("input keyevent KEYCODE_BACK")
        time.sleep(2)
    if not load:
        return False
    uncover_app()
    tap(*load[1])
    # Until the app has asked (the console's current text is not saved in a project, so it asks before
    # replacing it) or has taken the script, which puts the button away: a slow emulator takes a while.
    taken = False
    for _ in range(5):
        time.sleep(1.2)
        xml = ui_dump()
        load = node(xml, rid="importLoadButton")
        if "Replace the console" in html.unescape(xml):
            yes = node(xml, rid="android:id/button1")
            log("app asks before replacing unsaved console text; answering " + (yes[0].get("text", "?") if yes else "nothing found"))
            if not yes:
                return False
            tap(*yes[1])
            time.sleep(1)
            taken = True
        elif not load and f'resource-id="{PKG}:id/' in xml:
            taken = True
        else:
            log(f"the app has not answered to 'Load into console' yet; focus: {focus_info()}; windows: {overlay_windows()}")
            # Only when the tap went to the console: a button that takes no notice of a tap is a fault.
            if load and uncover_app():
                tap(*load[1])
        if taken:
            break
    if not taken:
        return False
    sh("input keyevent KEYCODE_HOME")
    time.sleep(1.5)
    return True


def share_to_project(text):
    """Shares [text] to the app and saves it with the Save-to-project dialog's suggested names."""
    assert all(32 <= ord(c) < 127 for c in text), "ASCII only"
    sh(f"am start -W -n {PKG}/.MainActivity -a android.intent.action.SEND -t text/plain "
       f"--es android.intent.extra.TEXT {shlex.quote(text)}")
    time.sleep(1.5)
    save = None
    for _ in range(3):
        save = node(ui_dump(), rid="importSaveButton")
        if save:
            break
        time.sleep(2)
    if not save:
        log(f"no 'Save to project' button; focus: {focus_info()}")
        return None
    tap(*save[1])
    time.sleep(1.5)
    xml = ui_dump()
    shown = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', xml)]
    log(f"save dialog shows: {shown[:12]}")
    ok = node(xml, rid="android:id/button1")
    if not ok:
        return None
    tap(*ok[1])
    time.sleep(1.2)
    sh("input keyevent KEYCODE_HOME")
    time.sleep(1.5)
    return shown


def picker_tap(text_re=None, desc_re=None, seconds=6, fallback=None):
    """Taps a row or button found in the accessibility tree. If the tree does not show it, taps
    [fallback] (x, y) instead when given, and says so. Returns where it tapped, or None."""
    found = wait_for(lambda: node(ui_dump(), text_re=text_re, desc_re=desc_re), seconds, every=1)
    if found:
        at = found[1]
    else:
        shown = [html.unescape(t) for t in re.findall(r'(?:text|content-desc)="([^"]+)"', ui_dump())]
        log(f"tree has no {text_re or desc_re}; showing {shown[:12]}; focus: {focus_info()}")
        if fallback is None:
            return None
        log(f"tapping its place in the list instead: {fallback}")
        at = fallback
    tap(*at)
    time.sleep(1.2)
    return at


def density():
    nums = re.findall(r"(\d+)", sh("wm density"))
    return int(nums[-1]) / 160.0 if nums else 2.625


def bubble_ring(name):
    """The colour of the icon's ring, top centre: "amber" (Touch control not working), "other", or None."""
    f = find_bubble()
    if not f:
        return None
    path = screenshot(name)
    cx = (f[0] + f[2]) // 2
    seen = []
    for y in range(f[1] + 1, f[1] + max(3, int(3 * density()))):
        r, g, b = pixel(path, cx, y)
        seen.append((r, g, b))
        if r > 170 and 110 < g < 190 and b < 90:
            return "amber"
    log(f"icon ring {f}: {seen}")
    return "other"


class Picker:
    """Where rows of the console's projects list are. The app gives them fixed heights: section
    30 dp, header 44 dp, item 52 dp, action ("from a .txt file") 48 dp; headers, items and actions
    are each followed by a 1 px line. The import / from-file row is at the top of each page."""

    def __init__(self, con, console):
        d = density()
        self.px = lambda v: int(v * d + 0.5)
        self.top = con.box["scriptTitle"][3]
        self.run_x = console[2] - self.px(30)
        self.open_x = console[0] + self.px(70)
        self.back_x = console[0] + self.px(36)

    def item(self, before_px, i):
        return self.top + before_px + i * (self.px(52) + 1) + self.px(52) // 2

    def root_project(self, i, recent=0):
        """A project row on the first page, below the import row; [recent] recently-run rows come before them."""
        before = self.px(48) + 1 + self.px(30) + (recent * (self.px(52) + 1) + self.px(30) if recent else 0)
        return self.open_x, self.item(before, i)

    def below_header(self):
        """Space taken by a page's header and its from-file row."""
        return self.px(44) + 1 + self.px(48) + 1

    def script_run(self, i):
        return self.run_x, self.item(self.below_header(), i)

    def script_open(self, i):
        return self.open_x, self.item(self.below_header(), i)

    def version_run(self, i):
        return self.run_x, self.item(self.below_header(), i)

    def header_back(self):
        """The "‹ back" end of a project's or script's header."""
        return self.back_x, self.top + self.px(44) // 2

    def import_row(self):
        """"Import a script from a .txt file", at the very top of the first page."""
        return self.open_x, self.top + self.px(48) // 2

    def file_row(self):
        """The from-file row right below a project's or script's header."""
        return self.open_x, self.top + self.px(44) + 1 + self.px(48) // 2

    def import_target(self, i):
        """A project row on the "Save … in" page that follows picking a file to import."""
        return self.open_x, self.item(self.px(44) + 1, i)

    def sort_button(self):
        """The small newest / oldest button at the right end of a project's or script's header."""
        return self.run_x, self.top + self.px(44) // 2


def screen_texts():
    return [html.unescape(t) for t in re.findall(r'text="([^"]+)"', ui_dump())]


def lock_is_gold(con, learned, name=None, show=False):
    """Whether the console's lock button is gold (locked), from the picture on screen."""
    from PIL import Image
    shot = screenshot(name or "07-lock")
    now = find_console()
    x1, y1, x2, y2 = con.box["btnLock"]
    if now and learned:
        dx, dy = now[0] - learned[0], now[1] - learned[1]
        x1, y1, x2, y2 = x1 + dx, y1 + dy, x2 + dx, y2 + dy
    img = Image.open(shot).convert("RGB")
    gold = sum(1 for r, g, b in img.crop((x1, y1, x2, y2)).getdata() if r > 190 and 140 < g < 235 and b < 130)
    if show and now:
        thumbnail(shot, name, width=720, crop=(now[0], now[1], now[2], now[1] + 330), force=True)
    log(f"lock button: {gold} gold points")
    return gold > 150


def lock_button(con, bubble, console):
    """During a run: the console's lock button lets touches through and locks them again, at once."""
    open_console(bubble)
    time.sleep(1)
    check("the console's lock button is gold while touches are locked", lock_is_gold(con, console, "07-lock-on", show=True))
    adb("logcat", "-c")
    tap_console(con, console, "btnLock")
    check("the lock button unlocks the screen in the middle of a run", wait_for(lambda: find_lock() is None, 5), str(find_lock()))
    check("the console stays open", find_console() is not None, str(overlay_windows()))
    check("the lock button has its normal colour then", not lock_is_gold(con, console, "07-lock-off", show=True))
    check("the script goes on", bool(wait_for(lambda: re.search(r"TICK\d+", script_log()), 5)), script_log()[-200:])
    tap_console(con, console, "btnLock")
    lock = wait_for(find_lock, 5)
    check("and locks it again", bool(lock) and lock[2] - lock[0] >= 1000 and lock[3] - lock[1] >= 1800, str(lock))
    time.sleep(0.5)
    check("the lock button is gold again", lock_is_gold(con, console))
    adb("logcat", "-c")
    tap(300, 1700)
    time.sleep(1.5)
    ui_log = adb("logcat", "-d", "-v", "raw", "-s", "RpaUi:I")
    check("touches are swallowed again", "touch blocked at 300,1700" in ui_log, ui_log[-300:])


def press_run(con, bubble):
    """Opens the console if needed and presses Run on a clean script log."""
    open_console(bubble)
    time.sleep(1)
    # ui_dump() suspends the touch service for a moment; let it reconnect before a script needs it.
    wait_for(touch_service_bound, 15)
    time.sleep(1.5)
    adb("logcat", "-c")
    con.tap("btnRun")


def wait_log(marker, seconds):
    """Waits until [marker], or a script error, shows up in the script log; returns the log."""
    wait_for(lambda: marker in script_log() or "✗" in script_log(), seconds)
    return script_log()


SHOTS_SCRIPT = 'print("SHOTS-START"); wait(4000); print("SHOTS-END");'
MAIN_SCRIPT = (
    'var t=OnScreenText(200,700);t.setTextSize(30);t.setText("HELLO 42");'
    't.setTextColor(Color("#000000"));t.setBackgroundColor(Color("#FF8000"));t.clickable(true);t.show();'
    'wait(2500);'
    'print("SIZE:"+Env.deviceW()+"x"+Env.deviceH());'
    'var c=Color.get(Point(204,704));print("BG:"+c.red()+","+c.green()+","+c.blue());'
    'var a=Color.getAll([Point(204,704),Point(-5,3),Point(205,705)]);print("ALL:"+a.size+","+(a[1]==null)+","+a[2].green());'
    'print("SHOT:"+screenshot("e2e full"));print("SHOTR:"+Region(180,680,520,170).screenshot("e2e region"));'
    'print("PRE:"+t.getClickState());click(Point(214,712),CParam(1,60,0,400));print("CLICK:"+t.getClickState());'
    'print("OCR:"+Region(180,680,520,170).readAsString());'
    'print("NUM:"+Region(180,680,520,170).readAsNumber(TParam.whitelist("0123456789"),-1));'
    'Cache.screen();var d=Color.get(Point(204,704));Cache.screenOff();print("CACHE:"+d.green());'
    't.setText("BYE");t.setBackgroundColor(Color("#00C000"));t.show();wait(1200);'
    'var e=Color.get(Point(204,704));print("BG2:"+e.red()+","+e.green()+","+e.blue());'
    'var s=Stopwatch(true);var n=0;while(n<20){Color.get(Point(5,5));n=n+1;}print("READS:"+s.elapsed());'
    'wait(1500);print("DONE");'
)
LOOP_SCRIPT = 'var k=0;while(true){k=k+1;print("TICK"+k);wait(300);}'
BAD_SCRIPT = 'var x=(1+;'
TYPED_SCRIPT = 'print("typed "+6*7);'


def device_time():
    """The phone's clock in logcat's format, to read only the log lines written after it."""
    return sh("date +%s").strip() + ".000"


def logs_since(since, *tags):
    return adb("logcat", "-d", "-v", "raw", "-T", since, "-s", *tags)


def settings_tap(text_re, seconds=25):
    """Taps a Settings item found by its text, scrolling the list down to it."""
    end = time.time() + seconds
    while time.time() < end:
        n = node(ui_dump(), text_re=text_re)
        if n:
            tap(*n[1])
            return True
        sh("input swipe 540 1900 540 1000 400")
        time.sleep(1)
    return False


def tls_port(since):
    """The port wireless debugging listens on: from adbd's property, or its log, or the app's log."""
    found = re.findall(r"_adb-tls-connect\._tcp on port (\d+)", logs_since(since, "RpaAdbPorts:I"))
    found += re.findall(r"adb wifi started on port (\d+)", logs_since(since, "adbd:I"))
    if found:
        return int(found[-1])
    p = sh("getprop service.adb.tls.port").strip()
    return int(p) if p.isdigit() and int(p) > 0 else 0


def notification_reply(action_re, text):
    """Types [text] into the setup notification's reply field, as a user does from the notification shade."""
    act, xml = None, ""
    for attempt in range(3):
        if attempt == 0:
            sh("cmd statusbar expand-notifications")
        else:
            sh("cmd statusbar collapse")
            time.sleep(1)
            sh("input swipe 540 5 540 1600 400")  # pull the shade down by hand
        time.sleep(2)
        xml = ui_dump()
        act = node(xml, text_re=action_re)
        if not act:
            # Collapsed: pull the notification open.
            title = node(xml, text_re=r"one-time setup")
            if title:
                x, y = title[1]
                sh(f"input swipe {x} {y} {x} {y + 500} 300")
                time.sleep(1.5)
                xml = ui_dump()
                act = node(xml, text_re=action_re)
        if act:
            break
        texts = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', xml)]
        log(f"no {action_re} in the notification shade yet: {texts[:30]} | {focus_info()}")
    if not act:
        sh("cmd statusbar collapse")
        return False
    tap(*act[1])
    time.sleep(1.5)
    sh(f"input text {text}")
    time.sleep(0.5)
    send = node(ui_dump(), desc_re=r"^send$")
    if send:
        tap(*send[1])
    else:
        sh("input keyevent 66")
    time.sleep(1.5)
    sh("cmd statusbar collapse")
    return True


def wifi_debugging_on():
    return sh("settings get global adb_wifi_enabled").strip() == "1"


def developer_options_ready():
    """Settings opens Developer options themselves, not its stand-in that only says they are off: it
    switches their screen on once it has seen them switched on."""
    out = sh("cmd package resolve-activity --brief -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
    return "DevelopmentSettings" in out and "Disabled" not in out


def wireless_setup():
    """The one-time setup on the phone itself: RPA Console pairs with wireless debugging (Android 12+)
    and gives itself the permission through it, as a user without a computer would: the pairing code
    is typed in RPA Console's notification while Settings shows it."""
    since = device_time()
    sh(f"pm revoke {PKG} {WRITE_SECURE}")
    sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    sh("settings put global development_settings_enabled 1")
    sh("settings put global adb_wifi_enabled 0")
    # Settings shows Developer options once it has seen them switched on, as after the 7 taps.
    sh("am start -W -f 0x10008000 -a android.settings.SETTINGS")
    if not wait_for(developer_options_ready, 6, 1):
        sh("am start -W -a android.settings.ACCESSIBILITY_SETTINGS")  # any settings page shows them
        if not wait_for(developer_options_ready, 8, 1):
            log("Settings has not shown Developer options yet: switching its screen on")
            for cls in ("DevelopmentSettingsDashboardActivity", "DevelopmentSettingsActivity"):
                sh(f"pm enable 'com.android.settings/.Settings${cls}'")
    check("Developer options can be opened", wait_for(developer_options_ready, 10, 1),
          sh("cmd package resolve-activity --brief -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS"))
    btn = main_find("autoTouchSetupButton")
    if not check("the main screen offers the setup on this phone", btn is not None):
        return
    tap(*btn[1])
    check("Set up on this phone opens Developer options", wait_for(lambda: "Development" in focus_info(), 10), focus_info())
    check("the setup notification asks for the pairing code",
          wait_for(lambda: "channel=rpa_setup" in sh("dumpsys notification --noredact | grep rpa_setup"), 10),
          logs_since(since, "RpaSetup:V")[-300:])
    time.sleep(6)  # the notification pops up over the top of the screen for a few seconds
    screenshot("14-setup-started")

    # What the Wireless debugging switch does; Android first asks whether to allow this network.
    sh("settings put global adb_wifi_enabled 1")
    for _ in range(10):
        time.sleep(1.5)
        if wifi_debugging_on() and tls_port(since):
            break
        allow = node(ui_dump(), text_re=r"^allow$")
        if allow:
            log("allowing wireless debugging on this network")
            tap(*allow[1])
    port = wait_for(lambda: wifi_debugging_on() and tls_port(since), 15) or 0
    if not check("wireless debugging comes on", port > 0,
                 sh("settings get global adb_wifi_enabled").strip() + " | " + focus_info()):
        thumbnail(screenshot("15-no-wireless-debugging"), "no-wireless-debugging", width=300, force=True)
        return
    log(f"wireless debugging on port {port}")

    # Developer options → Wireless debugging → Pair device with pairing code.
    if "Development" not in focus_info():
        sh("am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
        time.sleep(2)
    opened = False
    for attempt in range(3):
        if attempt:
            sh("input keyevent KEYCODE_BACK")
            time.sleep(1)
            sh("am start -W -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
            time.sleep(2)
        if not settings_tap(r"^wireless debugging$"):
            continue
        time.sleep(2)
        if settings_tap(r"^pair device with pairing code$", 12):
            opened = True
            break
        texts = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', ui_dump())]
        log(f"no pairing item yet: {texts[:40]} | {focus_info()} | adb_wifi_enabled="
            + sh("settings get global adb_wifi_enabled").strip())
    if not check("Pair device with pairing code opens from Wireless debugging", opened):
        thumbnail(screenshot("15-no-pair-item"), "no-pair-item", width=300, force=True)
        return
    code, pairing_port, texts = None, 0, []
    for _ in range(10):
        time.sleep(1)
        texts = [html.unescape(t).strip() for t in re.findall(r'text="([^"]*)"', ui_dump())]
        code = next((t for t in texts if re.fullmatch(r"\d{6}", t)), None)
        hostport = next((t for t in texts if re.search(r"\d+\.\d+\.\d+\.\d+:\d+$", t)), "")
        pairing_port = int(hostport.rsplit(":", 1)[1]) if hostport else 0
        if code:
            break
    screenshot("15-pairing-code")
    if not check("the pairing window shows a code", code is not None, str(texts[:14])):
        return
    log(f"pairing code {code}, pairing port {pairing_port}")

    # Type it in the notification, with the pairing window still open behind the notification shade.
    replied = device_time()
    if not check("the code can be typed in the setup notification", notification_reply(r"^enter code$", code)):
        thumbnail(screenshot("16-no-reply"), "no-reply", width=300, force=True)
        return

    # It pairs, connects and gives itself the permission. Where it cannot find a port by itself, it
    # asks for it: type the one the phone shows.
    granted, answered = False, set()
    end = time.time() + 90
    while time.time() < end:
        if "granted=true" in sh(f"dumpsys package {PKG} | grep -i WRITE_SECURE_SETTINGS"):
            granted = True
            break
        logs = logs_since(replied, "RpaSetup:V")
        for kind, value in (("pairing", pairing_port), ("debugging", port)):
            if f"asks for the {kind} port" in logs and kind not in answered:
                answered.add(kind)
                log(f"the setup asks for the {kind} port: typing {value}")
                notification_reply(r"^enter port$", value)
        if re.search(r"status: (That code|Could not|Android refused|The setup failed|No answer)", logs):
            break
        time.sleep(1)
    status = [l for l in logs_since(replied, "RpaSetup:V").splitlines() if l.strip()]
    screenshot("16-setup-done")
    if not check("the setup on the phone gives RPA Console the permission through wireless debugging", granted,
                 " / ".join(status)[-700:]):
        thumbnail(screenshot("16-setup-failed"), "setup-failed", width=300, force=True)
        return
    check("the setup switches wireless debugging off again",
          wait_for(lambda: sh("settings get global adb_wifi_enabled").strip() == "0", 10),
          sh("settings get global adb_wifi_enabled").strip())
    check("the setup notification says it is done",
          wait_for(lambda: "Done" in logs_since(replied, "RpaSetup:V"), 5), " / ".join(status)[-300:])

    # On a phone without a computer, the setup log on the main screen is the way to see what happened.
    sh("cmd statusbar collapse")
    log_button = main_find("autoTouchSetupLogButton")
    if check("the main screen offers the setup log", log_button is not None):
        tap(*log_button[1])
        xml = ""
        for _ in range(6):
            time.sleep(1)
            xml = ui_dump()
            if "permission given" in xml:
                break
        text = html.unescape(xml)
        ok = all(w in text for w in ("pairing on port", "paired", "permission given"))
        if not ok:
            ids = re.findall(r'resource-id="([^"]+)"', xml)
            log(f"setup log window: {focus_info()} | ids {ids[:20]} | texts {[t[:80] for t in re.findall(r'text=\"([^\"]+)\"', xml)][:20]}")
            thumbnail(screenshot("17-setup-log"), "setup-log", width=300, force=True)
        else:
            screenshot("17-setup-log")
        check("the setup log tells each step", ok, text[-300:] if ok else "")
        sh("input keyevent KEYCODE_BACK")


STUCK_X, STUCK_Y = 1060, 1300
STUCK_SCRIPT = (
    'print("STUCK-START");wait(30000);'
    f'var k=0;while(k<200){{click(Point({STUCK_X},{STUCK_Y}),CParam(1,60,0,1200));k=k+1;print("STUCK-TAP"+k);}}'
    'print("STUCK-END");'
)
TARGET = "com.android.settings"


def as_root(cmd):
    """Runs a shell command as root (the emulator images allow it)."""
    return sh("su 0 sh -c " + shlex.quote(cmd))


def stuck_message_showing():
    """True while Android's "isn't responding" message for the frozen app is on screen."""
    return bool(re.search(r"Window\{[^}]*Application Not Responding[^}]*\}", sh("dumpsys window windows")))


def tap_console(con, learned, rid, ms=0):
    """Taps one of the console's controls where it is now (the console may have been moved since), or
    keeps it pressed for [ms]."""
    x, y = con.pos[rid]
    now = find_console()
    if now and learned:
        x, y = x + now[0] - learned[0], y + now[1] - learned[1]
    if ms:
        sh(f"input swipe {int(x)} {int(y)} {int(x)} {int(y)} {ms}")
    else:
        tap(x, y)


def press_keys_at_frozen_app():
    """Two key presses for the app in front. They wait for it in the background (the command only
    returns when the app has answered)."""
    for _ in range(2):
        sh("input keyevent 59 </dev/null >/dev/null 2>&1 &")
        time.sleep(1.5)


def watch_log():
    return adb("logcat", "-d", "-v", "raw", "-s", "RpaWatch:D")


def not_responding(con, bubble, console):
    """An app that stops answering touches under a running script: Android's message is noticed,
    the script's touches are held, Wait is pressed, and the log says which touches came before it.

    The app is Settings, frozen with a stop signal. The script is started over the home screen and
    Settings is opened under it afterwards: Android 12 and later hide other apps' floating windows
    over Settings, the console and its Run button among them."""
    if "uid=0" not in sh("su 0 id"):
        check("the emulator gives a root shell (to freeze an app)", False, sh("su 0 id").strip()[:200])
        return
    sdk = int(sh("getprop ro.build.version.sdk").strip() or 0)
    sh("settings put global hide_error_dialogs 0")
    sh("setprop log.tag.RpaWatch DEBUG")  # the watch then also logs what it read from the screen
    if not check("script shared for the app that stops answering", share_script(STUCK_SCRIPT)):
        return
    sh(f"am force-stop {TARGET}")
    pid = ""
    try:
        open_console(bubble)
        time.sleep(1)
        # ui_dump() suspends the touch service for a moment; let it reconnect before a script needs it.
        wait_for(touch_service_bound, 15)
        time.sleep(1.5)
        adb("logcat", "-c")
        tap_console(con, console, "btnRun")
        out = wait_log("STUCK-START", 20)
        if not check("the script for the app that stops answering runs", "STUCK-START" in out,
                     out[-200:] + f" | windows {overlay_windows()}"):
            thumbnail(screenshot("14-no-run"), "no-run", width=300, force=True)
            return
        # The script waits 30 seconds before its first touch: time to put the app under it and freeze it.
        sh("am start -W -a android.settings.SETTINGS")
        wait_for(lambda: TARGET in focus_info(), 10)
        time.sleep(1)
        pids = sh(f"pidof {TARGET}").split()
        pid = pids[0] if pids else ""
        if pid:
            as_root(f"kill -STOP {pid}")
        state = sh(f"cat /proc/{pid}/stat").split(") ")[-1][:1] if pid else "?"
        if not check("the Settings app is in front and frozen", state == "T" and TARGET in focus_info(),
                     f"pid {pid}, state {state} | {focus_info()}"):
            return
        check("the script had not touched the screen yet", "STUCK-TAP" not in script_log(), script_log()[-100:])
        tapped = wait_for(lambda: "STUCK-TAP1" in script_log(), 50, every=0.5)
        check("the script touches the frozen app", bool(tapped), script_log()[-200:])

        # Android gives the app 5 seconds to answer, then collects its state, then shows the message.
        def showed():
            return "is not answering" in script_log() or stuck_message_showing()

        keys = sdk < 30
        if keys:
            # Android 10 only says so when a further key or touch has waited 5 seconds for the app,
            # and the script's next touches do not wait there: the touch lock, which is back in place
            # by then, gets them.
            press_keys_at_frozen_app()
        seen = wait_for(showed, 75 if not keys else 150, every=1)
        if not seen and not keys:
            log("no message after the script's touches alone; pressing keys as well")
            thumbnail(screenshot("14-no-anr-yet"), "no-anr-yet", width=300, force=True)
            keys = True
            press_keys_at_frozen_app()
            seen = wait_for(showed, 90, every=1)
        if not check("Android says the frozen app is not responding", bool(seen),
                     sh("dumpsys window windows | grep -i 'not responding'")[-300:]):
            thumbnail(screenshot("14-no-anr"), "no-anr", width=300, force=True)
            return
        log("the message came " + ("after key presses as well" if keys else "from the script's touches alone"))
        noticed = wait_for(lambda: "is not answering" in script_log(), 30, every=0.5)
        out = script_log()
        if not noticed:
            thumbnail(screenshot("14-not-noticed"), "not-noticed", width=300, force=True)
        check("the console's log says the app is not answering", bool(noticed), out[-300:] + " | " + watch_log()[-2500:])
        m = re.search(r"touches before it: tap at \((\d+), (\d+)\) ([\d.]+) s earlier", out)
        check("the log names the script's touches before the message",
              bool(m) and m.group(1, 2) == (str(STUCK_X), str(STUCK_Y)), out[-300:])
        pressed = wait_for(lambda: "Pressed Wait" in script_log(), 20, every=0.5)
        if not pressed:
            thumbnail(screenshot("14-not-pressed"), "not-pressed", width=300, force=True)
        check("Wait is pressed on the message", bool(pressed), script_log()[-300:] + " | " + watch_log()[-2500:])
        went = wait_for(lambda: not stuck_message_showing(), 15, every=0.5)
        check("the message goes away", bool(went), sh("dumpsys window windows | grep -i 'not responding'")[-300:])
        check("the frozen app was not closed", pid in sh(f"pidof {TARGET}").split(), sh(f"pidof {TARGET}"))
        watch = watch_log()
        log("how the message was noticed: " + " | ".join(l for l in watch.splitlines() if "reading the screen" in l)[-900:])
        check("the script's touches were held while the message was up",
              "a script touch waits for the message to go" in watch, watch[-600:])
        screenshot("14-after-wait")
        # The frozen app is closed, not woken: it would act on the touches that are waiting for it.
        sh(f"am force-stop {TARGET}")
        pid = ""
        sh("input keyevent KEYCODE_HOME")
        gone = wait_for(lambda: "The message has gone" in script_log(), 20, every=0.5)
        check("the log says the message has gone", bool(gone), script_log()[-300:])
        before = len(re.findall(r"STUCK-TAP", script_log()))
        time.sleep(4)
        check("the script touches again afterwards", len(re.findall(r"STUCK-TAP", script_log())) > before,
              script_log()[-200:])
    finally:
        if pid:
            as_root(f"kill -CONT {pid}")
        sh(f"am force-stop {TARGET}")
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1.5)
        if "STUCK-START" in script_log() and "■" not in script_log() and "✓" not in script_log():
            # With the console's Stop: a short tap (the script's own touches can cut a held icon short).
            if open_console(bubble):
                time.sleep(1)
                tap_console(con, console, "btnStop")
                wait_for(lambda: "■" in script_log() or "✓" in script_log(), 10)
            ended = "■" in script_log() or "✓" in script_log()
            check("the script stops when asked", ended, script_log()[-200:])
            if not ended:
                # It ends by itself after its last touch; nothing else can run before that.
                wait_for(lambda: "✓" in script_log() or "✗" in script_log(), 300, every=2)
        close_console(bubble)
        sh("setprop log.tag.RpaWatch INFO")
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1.5)


BLOCK_SCRIPT = 'print("BLOCK-START");var k=0;while(k<240){wait(500);k=k+1;}print("BLOCK-END");'
NOTE_TAG = "rpaDndTest"
# Set once Do Not Disturb has been seen to work during a run: the force-stop further on then also
# checks that a run cut short does not leave it on.
# A script for the search bar: two matches at the top, one at the very end, far below what the editor
# shows at once (the third shows only if the editor scrolls to it). Different cases on purpose. Run
# afterwards, its sum shows that searching left every part of it as it was.
FIND_SCRIPT = ('print("needle 1");var s=0;print("Needle 2");'
               + "".join(f"s=s+{i};" for i in range(500)) + 'print("NEEDLE 3 "+s);')
FIND_SUM = sum(range(500))


def amber_pixels(path, box):
    """How many pixels in [box] have the colour of the match shown by the search bar."""
    from PIL import Image
    with Image.open(path) as im:
        part = im.convert("RGB").crop(box)
        data = part.tobytes()
    return sum(1 for i in range(0, len(data), 3)
               if abs(data[i] - 210) < 30 and abs(data[i + 1] - 153) < 30 and abs(data[i + 2] - 34) < 40)


def find_count():
    n = node(ui_dump(), rid="findCount")
    return html.unescape(n[0].get("text", "")) if n else None


def find_in_script(con, bubble, console):
    """The search bar over the script: finds every match whatever its case, steps both ways and goes
    round, scrolls to the match and marks it, says when nothing matches, and closes leaving the
    script as it was."""
    if not check("script shared for the search bar", share_script(FIND_SCRIPT)):
        return
    if not check("console opens for the search bar", open_console(bubble)):
        return
    time.sleep(1)
    btn = node(ui_dump(), rid="btnFind")
    if not check("the console has a search button", bool(btn)):
        close_console(bubble)
        return
    # The search button also brings the script back if the console opened on the log.
    tap(*btn[1])
    time.sleep(1.5)
    xml = ui_dump()
    bar = {rid: node(xml, rid=rid) for rid in ("editor", "findInput", "findCount", "findPrev", "findNext", "findClose")}
    if not check("the search bar opens over the script", all(bar.values()), str([k for k, v in bar.items() if not v])):
        close_console(bubble)
        return
    box = bar["editor"][2]
    shot = screenshot("40-find-open")
    check("nothing is marked before typing", amber_pixels(shot, box) < 60, f"{amber_pixels(shot, box)} px")
    type_text("needle")
    time.sleep(1.5)
    text = find_count() or ""
    m = re.fullmatch(r"([123])/3", text)
    check("it finds all three, whatever their case", bool(m), repr(text))
    if not m:
        close_console(bubble)
        return
    i = int(m.group(1))
    tap(*bar["findNext"][1])
    time.sleep(1)
    text = find_count()
    check("the down arrow goes to the next match", text == f"{i % 3 + 1}/3", f"from {i}/3 to {text}")
    tap(*bar["findPrev"][1])
    time.sleep(0.8)
    tap(*bar["findPrev"][1])
    time.sleep(1)
    text = find_count()
    check("the up arrow goes back, round to the last from the first", text == f"{(i - 2) % 3 + 1}/3",
          f"from {i}/3 to {text}")
    # On to the last one, at the very end of the script.
    for _ in range(3):
        if find_count() == "3/3":
            break
        tap(*bar["findNext"][1])
        time.sleep(1)
    text = find_count()
    check("the down arrow reaches the match at the end", text == "3/3", repr(text))
    time.sleep(0.5)
    shot = screenshot("41-find-last")
    thumbnail(shot, "find-last")
    px = amber_pixels(shot, box)
    check("the editor scrolls to the match at the end and marks it", px > 300, f"{px} px")
    # Enter does what the keyboard's search key does: the next match, round to the first.
    sh("input keyevent KEYCODE_ENTER")
    time.sleep(1.2)
    text = find_count()
    check("Enter goes on to the next match, round to the first after the last", text == "1/3", repr(text))
    px = amber_pixels(screenshot("42-find-first"), box)
    check("and scrolls back up to it", px > 300, f"{px} px")
    type_text("x")
    time.sleep(1.5)
    text = find_count()
    check("it says when nothing matches", text == "No match", repr(text))
    sh("input keyevent KEYCODE_DEL")
    time.sleep(1.5)
    text = find_count()
    check("and finds again once the text matches", bool(text and text.endswith("/3")), repr(text))
    # Back first hides the keyboard, if it is up; then it closes the search bar, not the console.
    xml = ui_dump()
    close = node(xml, rid="findClose")
    if close:
        tap(*close[1])
    time.sleep(1.5)
    xml = ui_dump()
    check("the close button hides the search bar", node(xml, rid="findInput") is None and find_console() is not None)
    px = amber_pixels(screenshot("43-find-closed"), box)
    check("no marks are left after closing", px < 60, f"{px} px")
    # Back with the bar open closes the bar and keeps the console.
    tap(*btn[1])
    time.sleep(1.5)
    shown = node(ui_dump(), rid="findInput") is not None
    for _ in range(2):
        sh("input keyevent KEYCODE_BACK")
        time.sleep(1.2)
        if node(ui_dump(), rid="findInput") is None:
            break
    check("Back closes the search bar first, not the console",
          shown and node(ui_dump(), rid="findInput") is None and find_console() is not None)
    out = start_in_console(con, bubble, console, "NEEDLE 3 ")
    lines = [l.strip() for l in out.splitlines() if re.search("needle", l, re.I)]
    check("searching leaves the script as it was: it runs to the end with the same sum",
          lines == ["needle 1", "Needle 2", f"NEEDLE 3 {FIND_SUM}"], repr(lines))
    wait_for(lambda: "✓" in script_log() or "✗" in script_log(), 10)
    # A run that is over almost at once brings the console back with the result.
    wait_for(find_console, 5)
    close_console(bubble)
    time.sleep(1)


DND_READY = [False]


def zen_mode():
    return sh("settings get global zen_mode").strip()


def note_record(tag):
    """The part of `dumpsys notification` about the notification posted with [tag], or ""."""
    dump = sh("dumpsys notification --noredact")
    for part in re.split(r"\n(?=\s*NotificationRecord\()", dump):
        if f"|{tag}|" in part.split("\n", 1)[0] or f"tag={tag}" in part.split("\n", 1)[0]:
            return part[:4000]
    return ""


def note_intercepted(tag):
    """True or False: whether Do Not Disturb holds back the notification posted with [tag]; None if
    the dump does not tell."""
    m = re.search(r"\bm?[Ii]ntercept=(true|false)", note_record(tag))
    return None if not m else m.group(1) == "true"


def start_in_console(con, bubble, console, marker):
    """Presses Run in the console (wherever it is now) and waits for [marker] in the script log."""
    open_console(bubble)
    time.sleep(1)
    # ui_dump() suspends the touch service for a moment; let it reconnect before a script needs it.
    wait_for(touch_service_bound, 15)
    time.sleep(1.5)
    adb("logcat", "-c")
    tap_console(con, console, "btnRun")
    return wait_log(marker, 20)


def stop_in_console(con, bubble, console, ms=0):
    if open_console(bubble):
        time.sleep(1)
        tap_console(con, console, "btnStop", ms)
        wait_for(lambda: "■" in script_log() or "✓" in script_log(), 10)
    close_console(bubble)
    return "■" in script_log() or "✓" in script_log()


def block_notifications(con, bubble, console):
    """Do Not Disturb while a script runs: switched on from the main screen (which asks for the
    access first), on during the run with a notification held back, and back as it was after."""
    # Not Android's one-time "Do Not Disturb has changed" notice, which is about the phone, not the app.
    sh("settings put global show_zen_upgrade_notification 0")
    sh(f"cmd notification disallow_dnd {PKG}")
    on = main_find("blockNotifyOnButton")
    if not check("the main screen offers to block notifications", bool(on)):
        return
    tap(*on[1])
    asked = wait_for(lambda: "com.android.settings" in focus_info(), 8)
    check("switching it on without the access opens the Do Not Disturb access page", bool(asked), focus_info())
    screenshot("15-dnd-access")
    sh("input keyevent KEYCODE_BACK")
    time.sleep(1)
    check("the main screen asks for Do Not Disturb access", bool(main_find("blockNotifyAccessButton")))
    allowed = sh(f"cmd notification allow_dnd {PKG}")
    time.sleep(1)
    xml = main_screen()
    text = main_find("blockNotifyText")
    check("the main screen says notifications are blocked while a script runs",
          bool(text) and "Do Not Disturb" in html.unescape(text[0].get("text", "")),
          html.unescape(text[0].get("text", ""))[:160] if text else "missing")
    check("the access request goes away once it is given", main_find("blockNotifyAccessButton") is None, allowed[:200])
    sh("input keyevent KEYCODE_HOME")
    time.sleep(1)

    before = zen_mode()
    if not check("script shared for the run without notifications", share_script(BLOCK_SCRIPT)):
        return
    try:
        out = start_in_console(con, bubble, console, "BLOCK-START")
        if not check("the script runs", "BLOCK-START" in out, out[-200:]):
            return
        check("the log says Do Not Disturb is on", "Do Not Disturb is on" in script_log(), script_log()[-300:])
        on = wait_for(lambda: zen_mode() == "1", 5)
        check("Do Not Disturb is on while the script runs", bool(on), f"zen_mode {zen_mode()} (before {before})")
        posted = sh(f"cmd notification post -t {shlex.quote('RPA test')} {NOTE_TAG} {shlex.quote('Sent while a script runs')}")
        time.sleep(2)
        held = note_intercepted(NOTE_TAG)
        if held is None:
            log("no hold-back state for the test notification in the dump: " + posted.strip()[:200] + " | " +
                note_record(NOTE_TAG)[:600])
        else:
            check("a notification that comes during the run is held back", held, note_record(NOTE_TAG)[:600])
        screenshot("15-dnd-on")
        if on:
            DND_READY[0] = True
    finally:
        ended = stop_in_console(con, bubble, console)
    check("the script stops when asked", ended, script_log()[-200:])
    back = wait_for(lambda: zen_mode() == before, 5)
    check("Do Not Disturb is back as it was after the script", bool(back), f"zen_mode {zen_mode()} (before {before})")
    check("the log says Do Not Disturb is back", "back as you had it" in script_log(), script_log()[-300:])
    if note_intercepted(NOTE_TAG) is not None:
        check("the notification that came during the run shows afterwards", note_intercepted(NOTE_TAG) is False,
              note_record(NOTE_TAG)[:600])
    sh(f"cmd notification cancel {NOTE_TAG} 0 >/dev/null 2>&1")
    if not back:
        DND_READY[0] = False
        sh("cmd notification set_dnd off")


POPUP_PKG = "com.rpa.popuptest"
POPUP_APK = os.path.join(os.path.dirname(os.path.abspath(__file__)), "popup-app/build/outputs/apk/debug/popup-app-debug.apk")
# Touches the middle of the screen's lower part twice a second: where the windows come up.
POPUP_SCRIPT = 'print("POP-START");var k=0;while(k<400){click(Point(540,1750));wait(450);k=k+1;}print("POP-END");'


def popup_log():
    """What was touched in the stand-in game and in its windows: [(seconds, what)]."""
    out = adb("logcat", "-d", "-v", "epoch", "-s", "RpaPopupTest:I")
    return [(float(m.group(1)), m.group(2).strip()) for m in
            re.finditer(r"^\s*(\d+\.\d+).*?RpaPopupTest\s*:\s*(.*)$", out, re.M)]


def show_popup(kind):
    sh(f"am start -n {POPUP_PKG}/.GameActivity --es popup {kind}")


def popup_events(kind, seconds, until=None):
    """Shows a window of [kind] over the game and returns what happened from then on, for at most
    [seconds] (or until [until] is among it and the game is touched again)."""
    adb("logcat", "-c")
    show_popup(kind)

    def done():
        seen = [w for _, w in popup_log()]
        return until in seen and "GAME tap" in seen[seen.index(until):]
    if until:
        wait_for(done, seconds)
    else:
        time.sleep(seconds)
    return popup_log()


def popup_run(con, bubble, console):
    sh("input keyevent KEYCODE_HOME")
    sh(f"am start -n {POPUP_PKG}/.GameActivity")
    time.sleep(1.5)
    out = start_in_console(con, bubble, console, "POP-START")
    ok = check("a script runs over the stand-in game", "POP-START" in out, out[-200:])
    return ok and check("its touches reach the game", bool(wait_for(lambda: any(w == "GAME tap" for _, w in popup_log()), 8)))


def phone_popups(con, bubble, console):
    """Windows the phone puts over the game (low battery) are closed with the button that changes
    nothing while a script runs, the script's touches wait meanwhile, and the game's own are left."""
    if not check("the stand-in game is built", os.path.exists(POPUP_APK), POPUP_APK):
        return
    adb("install", "-r", POPUP_APK)
    sh("setprop log.tag.RpaWatch DEBUG")  # the watch then also logs what it read from the screen
    try:
        if not check("script shared for the run with pop-ups", share_script(POPUP_SCRIPT)) or not popup_run(con, bubble, console):
            return
        cases = [
            # kind, button to press, button that must not be pressed, seconds, what the window says
            ("battery", "Got it", "Battery saver", 25, "Less than 10% of battery remaining"),
            ("single", "Got it", None, 45, "Charging paused"),
            ("stock", "No thanks", "Turn on", 45, "Turn on Battery Saver?"),
        ]
        for kind, good, bad, seconds, words in cases:
            events = popup_events(kind, seconds, until=f"CLOSED {kind}")
            what = [w for _, w in events]
            opened = next((t for t, w in events if w == f"OPEN {kind}"), None)
            pressed = next((t for t, w in events if w == f"PRESSED {good}"), None)
            took = f"{pressed - opened:.1f} s after it opened" if opened and pressed else str(what[-8:])
            if not check(f"{kind} window: closed with {good}", pressed is not None, took):
                thumbnail(screenshot(f"16-{kind}-not-closed"), f"{kind}-not-closed", width=300, force=True)
                log("what was read: " + adb("logcat", "-d", "-v", "time", "-s", "RpaWatch:D", "RpaOcr:W")[-5000:])
            if bad:
                check(f"{kind} window: {bad} is never pressed", f"PRESSED {bad}" not in what, str(what[-8:]))
            if kind == "battery":
                # One may have been on its way when the window came up.
                check("the script's touches wait while it is up", what.count("CARD tap") <= 1, f"{what.count('CARD tap')} on the window")
            after = what[what.index(f"CLOSED {kind}"):] if f"CLOSED {kind}" in what else []
            check(f"{kind} window: the script goes on with the game", "GAME tap" in after, str(after[:4]))
            # The words may be read only once the window is closed, which takes its time here.
            # A letter may be misread ("renmaining").
            def told():
                said = script_log()
                quoted = re.findall(r'"([^"\n]+)"', said)
                return "goes on" in said and "Pressed" in said and all(
                    any(difflib.SequenceMatcher(None, t.lower(), q.lower()).ratio() >= 0.85 for q in quoted) for t in (words, good))
            wait_for(told, 60)
            check(f"{kind} window: the log says what it was and what was pressed", told(), script_log()[-400:])
            if kind == "battery":
                # Reading takes long on a busy phone, so the button is pressed first.
                noticed = watch_log()
                press_at = noticed.find("pressing the window's button")
                check("and before its words are read", 0 <= press_at < noticed.find("it said"), noticed[-400:])
            log(f"how the {kind} window was noticed: " + " | ".join(
                l for l in watch_log().splitlines() if "window" in l or "press" in l or "dim" in l or "said" in l)[-600:])
        # Buttons that take no touches: Back closes it.
        what = [w for _, w in popup_events("deaf", 30, until="CLOSED deaf")]
        check("a window whose buttons do not answer is closed with Back", "CLOSED deaf" in what, str(what[-6:]))
        # The game's own window is the script's business.
        show_popup("own")
        time.sleep(1)
        shot = screenshot("16-own-window")
        thumbnail(shot, "own-window")
        # (The first touches after the screen went dim may wait for the emulator to read it.)
        popup_events("own", 1)
        wait_for(lambda: [w for _, w in popup_log()].count("CARD tap") >= 5, 45)
        what = [w for _, w in popup_log()]
        check("a window of the game itself is left alone", "OPEN own" in what and not any(w.startswith("PRESSED") for w in what)
              and "CLOSED own" not in what, str(what[-6:]))
        check("and the script's touches still reach it", what.count("CARD tap") >= 5, f"{what.count('CARD tap')} touches")
        check("the script over the game stops when asked", stop_in_console(con, bubble, console), script_log()[-200:])

        # Switched off, everything stays as the phone does it.
        off = main_find("blockNotifyOffButton")
        if check("the option can be switched off", bool(off)):
            tap(*off[1])
            time.sleep(1)
            if popup_run(con, bubble, console):
                popup_events("battery", 8)
                wait_for(lambda: [w for _, w in popup_log()].count("CARD tap") >= 5, 45)
                what = [w for _, w in popup_log()]
                shot = screenshot("16-battery-window")
                thumbnail(shot, "battery-window", force=True)
                check("switched off, the window stays", "OPEN battery" in what and "PRESSED Got it" not in what
                      and what.count("CARD tap") >= 5, str(what[-6:]))
            # Pressed for longer than the script's touches are apart: each of them cancels the press.
            open_console(bubble)
            time.sleep(1)
            tap_console(con, console, "btnLock", ms=1500)
            check("the lock button answers though the script touches the screen", wait_for(lambda: find_lock() is None, 5), str(find_lock()))
            tap_console(con, console, "btnLock", ms=1500)
            # (It steps aside for each of the script's touches.)
            check("both ways", bool(wait_for(find_lock, 5, every=0.2)), str(overlay_windows()))
            check("the script without the option stops when asked, though it touches the screen during the press",
                  stop_in_console(con, bubble, console, ms=1500), script_log()[-200:])
            on = main_find("blockNotifyOnButton")
            if check("the option can be switched on again", bool(on)):
                tap(*on[1])
                time.sleep(1)
    finally:
        if not ("■" in script_log() or "✓" in script_log()):
            stop_in_console(con, bubble, console)
        sh("setprop log.tag.RpaWatch INFO")
        adb("uninstall", POPUP_PKG)
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1)


NOTE_SETTING = "disable_screen_share_protections_for_apps_and_notifications"
NOTE_WORDS = "Parcel 4711 is at the door"


def note_setting():
    return sh(f"settings get global {NOTE_SETTING}").strip()


def shade_texts(name=None):
    """What the notification shade shows; nothing if it does not open."""
    texts = []
    for _ in range(5):
        sh("cmd statusbar expand-notifications")
        time.sleep(2)
        xml = ui_dump()
        # On a slow emulator the Home key pressed before may only now close it again.
        if 'package="com.android.systemui"' in xml:
            texts = [html.unescape(t) for t in re.findall(r'text="([^"]+)"', xml)]
            break
        log(f"the notification shade is not open yet; focus: {focus_info()}")
    if name:
        screenshot(name)
    sh("cmd statusbar collapse")
    time.sleep(1)
    return texts


def console_from_main():
    """Starts the console with the main screen's button; its icon, or None."""
    play = node(main_screen(), rid="playButton")
    if not play:
        return None
    # Reading the screen switches Touch control off for a moment; without it the console does not start.
    wait_for(touch_service_bound, 15)
    time.sleep(1)
    tap(*play[1])
    icon = wait_for(find_bubble, 25)
    if not icon:
        log(f"the console did not start; focus: {focus_info()}")
        thumbnail(screenshot("17-not-started"), "not-started", width=300, force=True)
    return icon


def exit_console(con, console):
    """Closes the console completely: its close button, twice."""
    open_console(find_bubble())
    time.sleep(1)
    tap_console(con, console, "btnExit")
    time.sleep(0.7)
    tap_console(con, console, "btnExit")
    return bool(wait_for(lambda: not find_bubble(), 10))


def notification_text(con, console):
    """Android 15 and later hide what other apps' notifications say while the screen is shared, which
    it is while the console is open: they stay readable, and the phone's own setting comes back."""
    if int(sh("getprop ro.build.version.sdk").strip() or 0) < 35:
        log("this Android does not hide what notifications say while the screen is shared")
        return
    adb("install", "-r", "-g", POPUP_APK)
    sh(f"settings delete global {NOTE_SETTING}")
    try:
        sh(f"am start -n {POPUP_PKG}/.GameActivity --es note {shlex.quote(NOTE_WORDS)}")
        time.sleep(1.5)
        sh("input keyevent KEYCODE_HOME")
        shown = shade_texts()
        if not check("with the console closed, a notification says what it says", NOTE_WORDS in shown, str(shown)[:400]):
            return

        off = main_find("noteTextOffButton")
        if not check("the main screen offers to keep notifications readable", bool(off)):
            return
        tap(*off[1])
        time.sleep(1)
        if not check("the console starts with the option off", bool(console_from_main())):
            return
        sh("input keyevent KEYCODE_HOME")
        shown = shade_texts("17-note-hidden")
        check("with the option off, Android hides it while the console is open",
              "Popup test" in shown and NOTE_WORDS not in shown, str(shown)[:400])
        check("the phone's setting is not touched then", note_setting() in ("null", "0"), note_setting())
        check("the console closes", exit_console(con, console), str(overlay_windows()))

        on = main_find("noteTextOnButton")
        if not check("the option can be switched on", bool(on)):
            return
        tap(*on[1])
        time.sleep(1)
        # It may be just below the edge of the screen.
        said = main_find("noteTextText")
        check("it says that notifications stay readable", bool(said and said[0].get("text", "").startswith("On:")), str(said)[:200])
        if not check("the console starts with the option on", bool(console_from_main())):
            return
        log(f"the phone's setting right after the start: {note_setting()}")
        sh("input keyevent KEYCODE_HOME")
        shown = shade_texts("17-note-shown")
        check("a notification stays readable while the console is open", NOTE_WORDS in shown, str(shown)[:400])
        back = wait_for(lambda: note_setting() in ("null", "0"), 20)
        check("the phone's own setting is back a few seconds later", bool(back), note_setting())
        # One that comes later on, too.
        later = NOTE_WORDS.replace("4711", "4712")
        sh(f"am start -n {POPUP_PKG}/.GameActivity --es note {shlex.quote(later)}")
        time.sleep(1.5)
        sh("input keyevent KEYCODE_HOME")
        shown = shade_texts()
        check("and so does one that comes after that", later in shown, str(shown)[:400])
        check("the console closes again", exit_console(con, console), str(overlay_windows()))

        # Closed by the phone in those few seconds: put back the next time the app opens.
        started = console_from_main()
        TOUCH_EXPECTED[0] = False
        sh(f"am force-stop {PKG}")
        left = note_setting()
        sh(f"am start -W -n {PKG}/.MainActivity")
        back = wait_for(lambda: note_setting() in ("null", "0"), 15)
        check("closed right after the start, the app puts the phone's setting back when it opens again",
              bool(started and back), f"{left} when it was closed, then {note_setting()}")
        TOUCH_EXPECTED[0] = bool(wait_for(touch_service_bound, 20))
        check("Touch control is on again after that", TOUCH_EXPECTED[0], focus_info())
    finally:
        log("notification text: " + " | ".join(adb("logcat", "-d", "-v", "raw", "-s", "RpaNoteText:I", "SNPC:W").splitlines()[-12:])[-900:])
        sh("cmd statusbar collapse")
        sh(f"settings delete global {NOTE_SETTING}")
        adb("uninstall", POPUP_PKG)
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1)


def main():
    apk = sys.argv[1]
    os.makedirs(OUT, exist_ok=True)
    adb("wait-for-device")
    log("device: " + sh("getprop ro.build.version.release").strip() + " (API " +
        sh("getprop ro.build.version.sdk").strip() + "), " + sh("wm size").strip() + ", " + sh("wm density").strip())

    adb("uninstall", PKG)  # a clean start, also when this is a retry
    log(adb("install", "-r", "-g", apk, timeout=300).strip())
    # Touch control switching itself back on is tested near the end; until then the app may not do it.
    sh(f"pm revoke {PKG} {WRITE_SECURE}")
    sh(f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
    sh(f"appops set {PKG} PROJECT_MEDIA allow")
    sh("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    adb("logcat", "-c")

    log(sh(f"am start -W -n {PKG}/.MainActivity").strip().replace("\n", " | "))
    time.sleep(2.5)
    screenshot("01-main-before-setup")

    # Switch the touch service on the way the Settings screen would. Android 13+ treats that as a
    # "restricted setting" for apps that did not come from a store, hence the app-op first.
    service = f"{PKG}/{PKG}.TouchService"
    sh(f"appops set {PKG} ACCESS_RESTRICTED_SETTINGS allow")
    sh(f"settings put secure enabled_accessibility_services {service}")
    sh("settings put secure accessibility_enabled 1")
    if not wait_for(touch_service_bound, 20):
        log("touch service not bound; setting is now: " + sh("settings get secure enabled_accessibility_services").strip())
        log("accessibility state:\n" + "\n".join(sh("dumpsys accessibility").splitlines()[:45]))
        log("related log lines:\n" + "\n".join(
            l for l in adb("logcat", "-d", "-v", "brief").splitlines()
            if re.search(r"ccessibility|EnhancedConfirmation|restricted", l))[-3500:])
    TOUCH_EXPECTED[0] = check("touch service is bound", touch_service_bound())
    # Bring the main screen to the front again so that it shows the new state.
    xml = main_screen()
    screenshot("01-main")
    play = node(xml, rid="playButton")
    if not check("main screen shows the Start button", play is not None, focus_info()):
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
        focus = focus_info()
        if "MediaProjection" in focus or "systemui" in focus.lower():
            d = ui_dump()
            btn = node(d, text_re=r"^(start now|start|share screen|share|allow|next)$")
            log(f"consent dialog showing ({focus}); pressing {btn[0].get('text') if btn else 'nothing found'}")
            if btn:
                tap(*btn[1])
    if not check("floating icon appears after Start", bubble is not None, str(overlay_windows())):
        thumbnail(screenshot("02-no-bubble"), "no-bubble")
        return
    log(f"icon at {bubble}")
    time.sleep(1.5)
    screenshot("02-bubble")

    con = Console()
    if not check("tapping the icon opens the console", open_console(bubble), str(overlay_windows())):
        thumbnail(screenshot("03-no-console"), "no-console")
        return
    console = find_console()
    con.learn()
    check("console shows editor and Run/Stop", all(k in con.pos for k in ("editor", "btnRun", "btnStop", "btnClear", "btnTab")), str(con.pos))
    screenshot("03-console")
    docked = find_bubble()
    check("icon parks below the open console", bool(docked and docked[1] >= console[3] and docked != bubble), f"icon {docked}, console {console}")

    close_console(bubble)
    check("tapping the icon again closes the console", find_console() is None)
    time.sleep(0.8)
    check("icon returns to its place when the console closes", find_bubble() == bubble, f"{find_bubble()} vs {bubble}")

    # --- typing a script into the editor ------------------------------------------------------------
    open_console(bubble)
    time.sleep(1)
    log("focus with console open: " + focus_info())
    con.tap("editor")
    time.sleep(1.5)
    log("focus after tapping the editor: " + focus_info())
    type_text(TYPED_SCRIPT)
    time.sleep(1)
    thumbnail(screenshot("04-typed"), "typed", width=230, crop=(0, 0, 1080, 1500) if console else None)
    try:
        r, g, b = pixel(os.path.join(OUT, "04-typed.png"), console[0] + 300, console[1] + 60)
        check("console is visible in screen captures", (r, g, b) != (0, 0, 0), str((r, g, b)))
    except Exception as e:
        check("console is visible in screen captures", False, repr(e))
    ed = node(ui_dump(), rid="editor")
    log("editor node after typing: " + (str({k: ed[0].get(k) for k in ("text", "focused", "password", "hint")}) if ed else "missing"))
    press_run(con, bubble)
    out = wait_log("typed 42", 30)
    check("a script typed into the editor runs", "typed 42" in out, out[-300:])
    time.sleep(3.5)
    back = check("console comes back with the result of a short script", find_console() is not None)
    if not back:
        log(f"windows {overlay_windows()}; app log:\n" + adb("logcat", "-d", "-v", "time", "-s", "RpaUi:I", "RpaConsole:*")[-1500:])
    screenshot("05-result")
    close_console(bubble)

    # --- a shared script that draws, reads pixels, clicks and reads text ----------------------------
    size = re.search(r"(\d+)x(\d+)", sh("wm size"))
    if check("script shared from another app is accepted", share_script(MAIN_SCRIPT)):
        press_run(con, bubble)
        time.sleep(2.2)
        # A fresh emulator may take a while longer until the text is there; it stays for some seconds.
        for _ in range(4):
            shot = screenshot("06-running")
            if pixel(shot, 204, 704) == (255, 128, 0):
                break
            time.sleep(0.4)
        check("console folds away when the script starts", find_console() is None)
        try:
            check("on-screen text is drawn where the script asked", pixel(shot, 204, 704) == (255, 128, 0), str(pixel(shot, 204, 704)))
        except Exception as e:
            check("on-screen text is drawn where the script asked", False, repr(e))
        wait_log("DONE", 90)
        # The "finished" line is written just after the script's own last line.
        wait_for(lambda: "\u2713" in script_log() or "\u2717" in script_log(), 8)
        out = script_log()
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
        shot = re.search(r"SHOT:(.+)", out)
        region_shot = re.search(r"SHOTR:(.+)", out)
        check("screenshot() says where the picture goes",
              bool(shot and shot.group(1).strip().startswith("Pictures/RPA Console/Screenshots/e2e full")), shot.group(1) if shot else "none")
        full = pull_picture(shot.group(1) if shot else None, "11-script-screenshot.png")
        seen = re.search(r"SIZE:(\d+)x(\d+)", out)
        full_size = picture_size(full)
        check("screenshot() saves the whole screen as a picture in the gallery",
              bool(full and seen and full_size == (int(seen.group(1)), int(seen.group(2)))), f"{full} {full_size}")
        part = pull_picture(region_shot.group(1) if region_shot else None, "11-script-screenshot-region.png")
        part_size = picture_size(part)
        part_px = pixel(part, 24, 24) if part_size else None
        check("Region.screenshot() saves just that region, with exact colours",
              part_size == (520, 170) and part_px == (255, 128, 0), f"{part} {part_size} {part_px}")
        check("updating the on-screen text changes the screen", "BG2:0,192,0" in out)
        reads = re.search(r"READS:(\d+)", out)
        check("screen reads are paced like Macrorify by default", bool(reads and 400 <= int(reads.group(1)) <= 1500), reads.group(1) if reads else "none")
        check("script reported as finished", "✓" in out)
        time.sleep(1.5)

    # --- Stop button, then holding the icon ---------------------------------------------------------
    close_console(bubble)
    if check("loop script shared", share_script(LOOP_SCRIPT)):
        press_run(con, bubble)
        out = wait_log("TICK3", 20)
        check("endless script is running", "TICK3" in out)

        # The touch lock: a touch on the screen is swallowed, the icon still opens the console.
        lock = wait_for(find_lock, 5)
        w, h = (lock[2] - lock[0], lock[3] - lock[1]) if lock else (0, 0)
        check("a running script locks touches on the whole screen", w >= 1000 and h >= 1800, str(lock))
        before = focus_info()
        adb("logcat", "-c")
        tap(300, 1700)
        time.sleep(1.5)
        ui_log = adb("logcat", "-d", "-v", "raw", "-s", "RpaUi:I")
        check("a touch on the screen while a script runs is swallowed", "touch blocked at 300,1700" in ui_log,
              ui_log[-300:])
        def focused_app(info):
            apps = re.findall(r"mFocusedApp=(\S+)", info)
            return apps[-1] if apps else ""
        after = focus_info()
        check("the swallowed touch does not reach the app underneath", focused_app(before) == focused_app(after), after)
        check("the script keeps running under the lock", bool(re.search(r"TICK\d+", script_log())), script_log()[-200:])
        open_console(bubble)
        time.sleep(1)
        screenshot("07-running-console")
        lock_button(con, bubble, console)
        con.tap("btnStop")
        wait_for(lambda: "■" in script_log(), 10)
        out = script_log()
        check("Stop button stops the script", "■" in out, out[-200:])
        check("the touch lock ends with the script", wait_for(lambda: find_lock() is None, 5), str(find_lock()))
        ticks = len(re.findall(r"TICK", script_log()))
        time.sleep(1.5)
        check("no output after Stop", len(re.findall(r"TICK", script_log())) == ticks)
        # Switched off between runs, the next run does not lock.
        open_console(bubble)
        time.sleep(1)
        check("the lock button stays gold for the next run", lock_is_gold(con, console))
        tap_console(con, console, "btnLock")
        time.sleep(1)
        check("it can be switched off between runs", not lock_is_gold(con, console))
        close_console(bubble)

        press_run(con, bubble)
        out = wait_log("TICK3", 20)
        check("then a run does not lock the screen", "TICK3" in out and find_lock() is None, str(find_lock()))
        check("endless script is running again", "TICK3" in out)
        bx, by = centre(find_bubble())
        sh(f"input swipe {bx} {by} {bx} {by} 1300")
        wait_for(lambda: "■" in script_log(), 10)
        out = script_log()
        check("holding the icon stops the script", "■" in out, out[-200:])
        time.sleep(1)
        open_console(bubble)
        time.sleep(1)
        tap_console(con, console, "btnLock")
        time.sleep(1)
        check("the lock is on again for the runs after this", lock_is_gold(con, console))

    # --- a script with a mistake --------------------------------------------------------------------
    close_console(bubble)
    if check("broken script shared", share_script(BAD_SCRIPT)):
        press_run(con, bubble)
        out = wait_log("DONE", 15)
        check("syntax error is reported with its position", "✗" in out and "line 1" in out, out[-300:])
        time.sleep(1.5)
        check("console stays open to show the error", find_console() is not None)
        screenshot("08-error")

    # --- projects: save, run from the console's picker, new version, in-app screens -----------------
    close_console(bubble)
    shown = share_to_project('print("LIB-ONE");')
    check("Save to project suggests a new project and a script name",
          bool(shown and "My scripts" in shown and "Script 1" in shown), str(shown))
    if open_console(bubble):
        time.sleep(1)
        # After the failed script above the console opens on its log, which does not take focus
        # (so the accessibility tree does not show it): switch to the editor first.
        if not node(ui_dump(), rid="btnLibrary"):
            con.tap("btnTab")
            time.sleep(1)
        con.learn()
        if check("console shows Projects, Save and the jump buttons",
                 all(k in con.box for k in ("btnLibrary", "btnSave", "scriptTitle", "btnTop", "btnBottom")), str(con.pos)):
            picker = Picker(con, find_console())
            con.tap("btnLibrary")
            time.sleep(1.5)
            log("focus with the projects list open: " + focus_info())
            screenshot("09-picker")
            picker_tap(text_re=r"^My scripts$", fallback=picker.root_project(0))
            wait_for(touch_service_bound, 15)
            time.sleep(1)
            adb("logcat", "-c")
            # The editor still holds the broken script from above, which is in no project: the first
            # tap only warns that it would be replaced; a second tap replaces it and runs.
            at = picker_tap(desc_re=r"^Run Script 1$", fallback=picker.script_run(0))
            time.sleep(1.5)
            check("the first Run keeps unsaved editor text and warns", "▶ Run" not in script_log(), script_log()[-200:])
            if at:
                tap(*at)
            out = wait_log("LIB-ONE", 25)
            check("Run in the picker runs the saved script", "LIB-ONE" in out, out[-300:])
            check("the log names the project script and version", "My scripts › Script 1 · v1" in out, out[-300:])
            time.sleep(4)

            # Add a line at the very end with the jump button: the run is marked as edited, and Save
            # makes it version 2. (The console reopened on its log: the first tap brings back the
            # editor, the second puts the cursor at the end.)
            open_console(bubble)
            time.sleep(1)
            con.tap("btnBottom")
            time.sleep(1.5)
            con.tap("btnBottom")
            time.sleep(1.5)
            type_text('print("LIB-TWO");')
            time.sleep(1)
            press_run(con, bubble)
            out = wait_log("LIB-TWO", 25)
            check("a changed script runs and is marked as edited",
                  "LIB-TWO" in out and "· v1 (edited)" in out and "✗" not in out, out[-300:])
            check("text typed after the end button comes after the script", 0 <= out.find("LIB-ONE") < out.find("LIB-TWO"), out[-300:])
            time.sleep(4)
            open_console(bubble)
            time.sleep(1)
            con.tap("btnSave")
            time.sleep(1.5)
            press_run(con, bubble)
            out = wait_log("LIB-TWO", 25)
            check("Save made version 2, which runs", "LIB-TWO" in out and "My scripts › Script 1 · v2" in out
                  and "edited" not in out and "✗" not in out, out[-300:])
            time.sleep(4)

            # Back to version 1 from the version list.
            open_console(bubble)
            time.sleep(1)
            con.tap("btnLibrary")
            time.sleep(1.5)
            picker_tap(text_re=r"^Script 1$", fallback=picker.script_open(0))
            screenshot("10-versions")

            # The console can add a version from a text file: its row opens Android's file picker
            # (the console steps aside) and the console comes back when the picker closes.
            picker_tap(text_re=r"New version from a \.txt file", fallback=picker.file_row())
            opened = wait_for(lambda: "documentsui" in focus_info().lower(), 12)
            check("New version from a .txt file opens Android's file picker", opened, focus_info())
            check("the console steps aside while the file picker is open", find_console() is None)
            sh("input keyevent KEYCODE_BACK")
            back = wait_for(find_console, 8)
            check("the console comes back when the file picker closes", back is not None, str(overlay_windows()))
            time.sleep(1)
            # The small sort button turns the list around: v2, v1 becomes v1, v2.
            picker_tap(desc_re=r"^Sorted newest first", fallback=picker.sort_button())
            flipped = node(ui_dump(), desc_re=r"^Sorted oldest first")
            log("sort button after the tap: " + ("oldest first" if flipped else "not in the tree"))
            screenshot("10b-oldest-first")
            wait_for(touch_service_bound, 15)
            time.sleep(1)
            adb("logcat", "-c")
            # By position on purpose: the first row must now be the oldest version.
            tap(*picker.version_run(0))
            out = wait_log("LIB-ONE", 25)
            check("the sort button puts the oldest version first", "LIB-ONE" in out and "· v1" in out and "LIB-TWO" not in out, out[-300:])
            check("an older version runs from the version list", "LIB-ONE" in out and "· v1" in out and "LIB-TWO" not in out, out[-300:])
            time.sleep(4)

            # Import a .txt file from the top of the projects list: pick the file, choose the
            # project, and the new script opens in the editor, ready to run.
            local = os.path.join(OUT, "e2eimport.txt")
            with open(local, "w") as f:
                f.write('print("IMPORTED-"+(6*7));\n')
            adb("push", local, "/sdcard/Download/e2eimport.txt")
            sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/e2eimport.txt")
            open_console(bubble)
            time.sleep(1)
            con.tap("btnLibrary")  # the console reopened on its log after the run
            time.sleep(1.5)
            picker_tap(text_re=r"^‹ My scripts$", fallback=picker.header_back())
            picker_tap(text_re=r"^‹ Projects$", fallback=picker.header_back())
            screenshot("12-projects-top")
            picker_tap(text_re=r"Import a script from a \.txt file", fallback=picker.import_row())
            opened = wait_for(lambda: "documentsui" in focus_info().lower(), 12)
            check("Import a .txt file, at the top of the projects list, opens Android's file picker", opened, focus_info())
            chosen = choose_in_file_picker("e2eimport.txt") if opened else False
            check("the file can be chosen in the file picker", chosen)
            back = wait_for(find_console, 10)
            check("the console comes back after a file is chosen", back is not None, str(overlay_windows()))
            time.sleep(1)
            screenshot("12b-import-where")
            wait_for(touch_service_bound, 15)
            time.sleep(1)
            picker_tap(text_re=r"^My scripts$", fallback=picker.import_target(0))
            time.sleep(1.5)
            screenshot("12c-imported")
            adb("logcat", "-c")
            press_run(con, bubble)
            out = wait_log("IMPORTED-42", 25)
            check("choosing the project saves the file there and opens it, ready to run",
                  "IMPORTED-42" in out and "My scripts › e2eimport · v1" in out, out[-300:])
            time.sleep(4)
        close_console(bubble)

    # The in-app Projects screens show the same project, script and versions.
    xml = main_screen()
    projects = node(xml, rid="projectsButton")
    if projects is None:
        sh("input swipe 540 1700 540 900 300")
        time.sleep(1)
        projects = node(ui_dump(), rid="projectsButton")
    if check("main screen has Projects", projects is not None):
        tap(*projects[1])
        time.sleep(1.5)
        texts = screen_texts()
        check("Projects screen lists the project", "My scripts" in texts, str(texts[:15]))
        if picker_tap(text_re=r"^My scripts$"):
            texts = screen_texts()
            check("project screen lists the script", "Script 1" in texts, str(texts[:15]))
            if picker_tap(text_re=r"^Script 1$"):
                texts = screen_texts()
                screenshot("10-projects-app")
                check("script screen lists both versions", any(t.startswith("v2") for t in texts) and any(t.startswith("v1") for t in texts), str(texts[:20]))
                check("script screen offers Play", any(t.startswith("▶ Play v") for t in texts), str(texts[:20]))
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1)

    # --- screen recording: a recorded run behaves normally, and the video lands in the gallery -------
    close_console(bubble)
    rec = main_find("recordRunsButton")
    if check("main screen offers screen recording", rec is not None):
        tap(*rec[1])
        time.sleep(1)
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1.5)
        if check("script shared for the recorded run", share_script(MAIN_SCRIPT)):
            press_run(con, bubble)
            wait_log("DONE", 90)
            wait_for(lambda: "Screen recording saved" in script_log() or "could not start" in script_log(), 20)
            out = script_log()
            log("recorded run log:\n" + out)
            check("a run is recorded", "Recording the screen" in out, out[-300:])
            check("a recorded run still reads pixels, clicks and reads text",
                  all(k in out for k in ("BG:255,128,0", "CLICK:1", "NUM:42", "BG2:0,192,0", "DONE")), out[-400:])
            listing = sh('ls -l "/sdcard/Movies/RPA Console/"')
            log("videos: " + listing.strip()[-400:])
            sizes = [int(n) for n in re.findall(r"\s(\d+)\s+\d{4}-\d\d-\d\d", listing)]
            check("the recording is saved as a video in Movies/RPA Console",
                  "Screen recording saved" in out and ".mp4" in listing and any(n > 20000 for n in sizes), listing[-300:])
        # --- screenshots instead of a video: one every second of the run, into the gallery ----------
        shots_btn = main_find("recordShotsButton")
        if check("main screen offers screenshots instead of a video", shots_btn is not None):
            tap(*shots_btn[1])
            time.sleep(1)
            one = main_find("shot1Button")
            if check("screenshots offer a choice of interval", one is not None):
                tap(*one[1])
                time.sleep(1)
            sh("input keyevent KEYCODE_HOME")
            time.sleep(1.5)
            if check("script shared for the run with screenshots", share_script(SHOTS_SCRIPT)):
                press_run(con, bubble)
                wait_log("SHOTS-END", 40)
                wait_for(lambda: "screenshots saved" in script_log() or "screenshot saved" in script_log()
                         or "could not" in script_log(), 20)
                out = script_log()
                log("screenshot run log:\n" + out)
                check("a run takes a screenshot every second", "Taking a screenshot every 1 s" in out, out[-300:])
                listing = sh('ls -lR "/sdcard/Pictures/RPA Console/"')
                log("screenshots: " + listing.strip()[-600:])
                jpgs = re.findall(r"\s(\d+)\s+\d{4}-\d\d-\d\d\s+\d\d:\d\d\s+(\d{4} [\d.]+\.jpg)", listing)
                check("the screenshots are saved in Pictures/RPA Console",
                      "screenshots saved: Pictures/RPA Console/RPA Console " in out and len(jpgs) >= 3
                      and all(int(size) > 5000 for size, _ in jpgs), f"{len(jpgs)} pictures")
                folders = re.findall(r"^/sdcard/Pictures/RPA Console/(RPA Console [^:]+):", listing, re.M)
                if jpgs and folders:
                    local = os.path.join(OUT, "shot.jpg")
                    adb("pull", f"/sdcard/Pictures/RPA Console/{folders[-1]}/{jpgs[0][1]}", local)
                    try:
                        from PIL import Image
                        img = Image.open(local).convert("RGB")
                        m = re.search(r"(\d+)x(\d+)", sh("wm size").strip().splitlines()[-1])
                        screen = (int(m.group(1)), int(m.group(2))) if m else None
                        colours = len(img.resize((64, 64)).getcolors(64 * 64) or [])
                        check("a screenshot is the whole screen", screen is not None and img.size == screen,
                              f"{img.size} vs {screen}")
                        check("a screenshot shows the screen, not a blank picture", colours > 20, f"{colours} colours")
                        thumbnail(local, "screenshot", width=200)
                    except Exception as e:
                        check("a screenshot can be opened as a picture", False, str(e))
        video = main_find("recordVideoButton")
        if video:
            tap(*video[1])
            time.sleep(1)
        off = main_find("recordOffButton")
        if off:
            tap(*off[1])
            time.sleep(1)
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1.5)

    # --- without Touch control, Run does not run: it opens the Touch control settings ----------------
    check("the icon is not orange while Touch control works",
          wait_for(lambda: bubble_ring("10-ring-on") == "other", 5))
    TOUCH_EXPECTED[0] = False
    sh("settings delete secure enabled_accessibility_services")
    wait_for(lambda: not touch_service_bound(), 15)
    ring = wait_for(lambda: bubble_ring("10-ring-off") == "amber", 8)
    if not ring:
        thumbnail(os.path.join(OUT, "10-ring-off.png"), "ring-off", width=300, force=True)
    check("the icon turns orange as soon as Touch control stops", ring)
    if open_console(bubble):
        time.sleep(1)
        now = find_console()
        st = node(ui_dump(), rid="status")
        if st:
            check("the console's status line warns that Touch control is off",
                  "Touch control" in html.unescape(st[0].get("text", "")), st[0].get("text"))
        else:
            log("the status line is not in the accessibility dump on this Android version")
        # Tap Run where it is now, relative to the console (which may not be where it was learned).
        rx, ry = con.pos["btnRun"]
        if now and console:
            rx, ry = rx + now[0] - console[0], ry + now[1] - console[1]
        adb("logcat", "-c")
        tap(rx, ry)
        opened = wait_for(lambda: "com.android.settings" in focus_info(), 10)
        if not opened:
            log(f"after tapping Run at {(rx, ry)}: windows {overlay_windows()}, console {now}")
            thumbnail(screenshot("11-no-touch"), "no-touch", width=300, force=True)
        check("Run without Touch control opens its settings page", opened, focus_info())
        time.sleep(2)
        check("no script runs without Touch control", "▶ Run" not in script_log(), script_log()[-200:])
        check("the console makes room for the settings page", find_console() is None)
        sh("input keyevent KEYCODE_HOME")
        time.sleep(1)
    # Touch control back on, for what follows.
    sh(f"settings put secure enabled_accessibility_services {PKG}/{PKG}.TouchService")
    TOUCH_EXPECTED[0] = bool(wait_for(touch_service_bound, 20))
    check("the icon is no longer orange once Touch control is back",
          wait_for(lambda: bubble_ring("12-ring-back") == "other", 8))

    # --- dragging the console by its top bar moves it, and it stays where it was put ----------------
    if open_console(bubble):
        time.sleep(1)
        before = find_console()
        if "btnStop" in con.pos and "btnPaste" in con.pos:
            # An empty part of the top bar, between Stop and Paste.
            x = (con.pos["btnStop"][0] + con.pos["btnPaste"][0]) // 2
            y = con.pos["btnStop"][1]
            sh(f"input swipe {x} {y} {x} {y + 600} 800")
            time.sleep(1.5)
            after = find_console()
            moved = bool(before and after and 450 <= after[1] - before[1] <= 750)
            check("dragging the console's top bar moves it", moved, f"{before} -> {after}")
            close_console(bubble)
            time.sleep(1)
            open_console(bubble)
            time.sleep(1)
            again = find_console()
            check("the console reopens where it was dragged", bool(after and again and abs(again[1] - after[1]) <= 10),
                  f"{after} vs {again}")
            icon = find_bubble()
            check("the icon stays clear of the moved console",
                  bool(icon and again and (icon[1] >= again[3] or icon[3] <= again[1])), f"icon {icon}, console {again}")
            # Back to the top, for what follows.
            if again:
                sh(f"input swipe {x} {y + (again[1] - before[1])} {x} {y} 800")
                time.sleep(1.5)
        close_console(bubble)

    # --- finding text in the script -------------------------------------------------------------------
    find_in_script(con, bubble, console)

    # --- an app that stops answering under a running script ------------------------------------------
    not_responding(con, bubble, console)

    # --- notifications blocked while a script runs ---------------------------------------------------
    block_notifications(con, bubble, console)

    # --- windows the phone puts over the game while a script runs --------------------------------------
    phone_popups(con, bubble, console)

    # --- with the one-time permission, Touch control switches itself back on -------------------------
    sh(f"pm grant {PKG} {WRITE_SECURE}")
    granted = sh(f"dumpsys package {PKG} | grep -i 'WRITE_SECURE_SETTINGS'").strip()
    check("the one-time permission for switching back on can be given with adb", "granted=true" in granted, granted)
    # The phone switches it off while the console runs: it comes back by itself.
    sh("settings delete secure enabled_accessibility_services")
    back = wait_for(touch_service_bound, 20)
    check("Touch control switches itself back on while the console runs", back,
          sh("settings get secure enabled_accessibility_services").strip())
    # Like Xiaomi closing the app from Recent apps: a force stop, and the switch is off. Opening the
    # app switches it back on, with no settings page.
    # With a script running that has Do Not Disturb on: opening the app again puts it back as it was.
    zen_before = zen_mode()
    cut_short = False
    if DND_READY[0] and share_script(BLOCK_SCRIPT):
        out = start_in_console(con, bubble, console, "BLOCK-START")
        cut_short = "BLOCK-START" in out and bool(wait_for(lambda: zen_mode() == "1", 5))
        log(f"a run with Do Not Disturb on is about to be cut short: {cut_short} (zen_mode {zen_mode()})")
    TOUCH_EXPECTED[0] = False
    sh(f"am force-stop {PKG}")
    if cut_short:
        log(f"after the app was closed mid-run, zen_mode is {zen_mode()}")
    sh("settings delete secure enabled_accessibility_services")
    wait_for(lambda: not touch_service_bound(), 10)
    sh(f"am start -W -n {PKG}/.MainActivity")
    back = wait_for(touch_service_bound, 20)
    check("after the app was closed completely, opening it switches Touch control back on", back,
          sh("settings get secure enabled_accessibility_services").strip() + " | " + focus_info())
    if cut_short:
        restored = wait_for(lambda: zen_mode() == zen_before, 10)
        check("a run cut short does not leave Do Not Disturb on once the app opens again", bool(restored),
              f"zen_mode {zen_mode()} (before {zen_before})")
        if not restored:
            sh("cmd notification set_dnd off")
    TOUCH_EXPECTED[0] = bool(back)
    check("no settings page opened for it", "com.android.settings" not in focus_info(), focus_info())
    state = node(main_screen(), rid="touchState")
    check("the main screen reports Touch control as On again", bool(state and state[0].get("text") == "On"),
          state[0].get("text") if state else "missing")
    auto = main_find("autoTouchText")
    text = html.unescape(auto[0].get("text", "")) if auto else ""
    check("the main screen says Touch control switches back on by itself", "by itself" in text, text[:160])
    screenshot("13-auto-touch")

    # --- what notifications say while the console is open -------------------------------------------
    notification_text(con, console)

    # --- the same one-time setup without a computer: pairing with wireless debugging -----------------
    if int(sh("getprop ro.build.version.sdk").strip() or 0) >= 31:
        try:
            wireless_setup()
        finally:
            sh("cmd statusbar collapse")
            sh("settings put global adb_wifi_enabled 0")
            sh("input keyevent KEYCODE_HOME")
    else:
        log("the setup on the phone needs Android 12; this is " + sh("getprop ro.build.version.release").strip())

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
                      "RpaOverlay:V", "RpaOcr:V", "RpaUi:V", "RpaHost:V", "RpaAutoTouch:V", "RpaSetup:V", "RpaAdbPorts:V",
                      "RpaWatch:V", "RpaQuiet:V", "AndroidRuntime:E")[-6000:])
        except Exception:
            pass
    if FAILURES:
        print(f"\nE2E FAILED: {len(FAILURES)} check(s): " + "; ".join(FAILURES))
        sys.exit(1)
    print("\nE2E PASSED")
