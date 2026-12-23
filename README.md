# RPA Console

[![Build](https://github.com/MohamedYassineBenomar/RPA-OPEN-SOURCEANDROID-AUTOMATION-MOBILE-APP/actions/workflows/build.yml/badge.svg)](https://github.com/MohamedYassineBenomar/RPA-OPEN-SOURCEANDROID-AUTOMATION-MOBILE-APP/actions/workflows/build.yml)

**[⬇ Download RPA-Console.apk](https://github.com/MohamedYassineBenomar/RPA-OPEN-SOURCEANDROID-AUTOMATION-MOBILE-APP/releases/latest/download/RPA-Console.apk)**
(latest version, Android 8.0 or newer) · [all releases](https://github.com/MohamedYassineBenomar/RPA-OPEN-SOURCEANDROID-AUTOMATION-MOBILE-APP/releases)

An open-source Android app that runs automation scripts on top of any other app, in the style of
the Macrorify console. Press **Start console**, a floating `>_` icon appears; tap it to open a
console, paste a script, press **Run**.

Scripts can read pixel colours from the screen, tap and swipe, draw text on screen, and read text
(OCR). The scripting language follows Macrorify's EMScript, so scripts written for it — `fun`,
`var`, `Point`, `Color.getAll`, `click`, `CParam`, `OnScreenText`, `Region.readAsNumber` … — run
unchanged.

The app works fully offline. It holds the network permission only for the one-time
[setup on the phone](#touch-control-that-switches-itself-back-on), which talks to the phone's own
wireless debugging at `127.0.0.1`; nothing is sent to any other address (the text-reading library's
usage reports are cut out of the app).

## Install

1. On your phone, tap
   [Download RPA-Console.apk](https://github.com/MohamedYassineBenomar/RPA-OPEN-SOURCEANDROID-AUTOMATION-MOBILE-APP/releases/latest/download/RPA-Console.apk).
2. Open the downloaded file and allow your browser or file manager to install apps when asked.
   If Play Protect asks, choose to install anyway: the app is not from the Play Store.

Requires Android 8.0 or newer.

## One-time setup

Open **RPA Console**. The main screen lists what it needs:

| Permission | Why |
| --- | --- |
| **Display over other apps** | Shows the floating icon and console on top of other apps. |
| **Touch control** (accessibility service) | Performs the taps and swipes your script asks for. It requests gesture access only — it does not read screen content. |
| **Notifications** (optional) | Shows the "console is running" notification with Stop buttons. |

On Android 13 and later the Touch control switch may be greyed out with *"Restricted setting"*,
because the app was not installed from an app store. Tap **App info** on the main screen, then
**⋮** in the top-right corner → **Allow restricted settings**, and switch Touch control on again.

Nothing runs until these are in place: **Start console**, **Play** and **Run** check them first
and, when one is missing, open the exact settings page that grants it (Display over other apps, or
the Touch control switch) instead of starting.

Touch control counts only when it is really working, not just switched on: Android can stop it
(after a force stop, a crash, or on some phones an update) while its switch still shows as on. The
floating icon **turns orange** the moment Touch control is not working, and back as soon as it
works again, so you know before pressing Run. The console's status line then says so; tap it to
go straight to the switch. If it already shows as on, switch it off and on again. The main screen
shows Touch control as **Not working** in that case.

### Touch control that switches itself back on

Some phones — Xiaomi, Redmi and POCO in particular — close apps completely when you swipe them
away in Recent apps or when battery saver steps in, and Android then switches the app's Touch
control **off**. Switching it on again means the settings page and its warning, every time.

RPA Console can switch it back on **by itself**, within a second and with no settings page, once
you give it one permission. It is given **once**, through Android's debugging — on the phone
itself, no computer needed (Android 12 and later), or from a computer.

**On the phone itself (Android 12 and later):**

1. Connect to Wi-Fi (any network; nothing is sent over it). On Xiaomi, Redmi and POCO first switch
   on **USB debugging (Security settings)** in *Developer options*.
2. On the main screen tap **Set up on this phone**. Developer options opens, and RPA Console shows a
   *one-time setup* notification. (If Developer options is off, tap *OS version* / *Build number*
   seven times in About phone first.)
3. Tap **Wireless debugging**, switch it on (allow it on this network), then tap **Pair device with
   pairing code**.
4. Keep the code on screen, pull down the notification bar, tap **Enter code** in RPA Console's
   notification and type the 6-digit code.

RPA Console pairs with the phone, gives itself the permission and switches wireless debugging off
again if it was off. If the notification asks for a port, tap **Enter port** and type the number
after the `:` that the phone shows (in the pairing window, or under *IP address & port* in Wireless
debugging).

The notification shows each step (pairing, connecting) and never waits more than 45 seconds: if
nothing answers, it says at which step. On Xiaomi, set RPA Console's *Battery saver* to *No
restrictions* first (App info → Battery saver), so that it keeps working while you are in Settings.
The main screen shows the setup's last message and a **Setup log** button: it lists every step, and
**Copy** puts it on the clipboard to send when asking for help.

**From a computer:** switch on **USB debugging** (and on Xiaomi, Redmi and POCO also **USB
debugging (Security settings)**), connect the phone to a computer with
[platform-tools](https://developer.android.com/tools/releases/platform-tools) and run (the main
screen has a **Copy the command** button):

```
adb shell pm grant com.rpa.console android.permission.WRITE_SECURE_SETTINGS
```

The permission stays until the app is uninstalled — updates keep it. From then on the main
screen's Touch control card shows **Switch back on by itself: On / Off**. With it on, opening the
app, starting the console, pressing Run or the phone switching Touch control off brings it back by
itself; a Run pressed meanwhile starts the script as soon as Touch control works.

On Xiaomi phones it also helps to **lock** RPA Console in Recent apps (hold its card, tap the lock)
so that clearing recent apps does not close it, and to set *Battery saver* to *No restrictions*
(App info → Battery saver).

When you press **Start console**, Android asks to share your screen. Choose the **entire screen**.
This is how scripts see pixel colours; nothing is recorded, stored or sent anywhere.

## Using the console

- **Tap the floating icon** to open the console; tap it again (or press Back) to close it. Drag the
  icon to move it. Drag the console by either of its top bars to move it; it reopens where you
  left it.
- **Paste** inserts the clipboard; **Clear** empties the editor (it turns into **Undo** for a few
  seconds). The script is saved automatically.
- The two arrow buttons next to **Save** jump straight to the top or the very end of the script.
- The **lock** button (next to the script's name) locks and unlocks the screen for your touches
  while a script runs; it is gold while locked. See [Touch lock](#touch-lock).
- The **magnifier** button (left of the arrows) opens a search bar over the script. Type what you
  are looking for: every place it appears is marked, the count shows which one you are on
  (`2/7`), and the script scrolls to it. Upper and lower case do not matter. The **⌄** button (or
  the keyboard's search key) goes to the next match, **⌃** to the previous one; both go round at
  the end. Select a word in the script first to search for it at once. **✕** or Back closes the
  bar and leaves the match selected in the script; the search never changes the script.
- A script can also be sent to the app: use **Share** on the text in any app (or open a `.txt`
  file) and pick RPA Console, then tap **Load into console**.
- **Run** starts the script. The console folds away so the script can see and touch the whole
  screen; the icon turns green while it runs.
- **Stop** ends the script. Holding the floating icon also stops it, without opening the console.
- **Log** shows `print()` output and errors, with line and column. If a script fails, the console
  reopens on the log.
- No pop-up messages cover your game: what happened (a run ending, a save, a saved screen recording,
  what Play loaded) is shown on the console's status line and in **Log**. Only a script's own
  `Sys.toast()` shows a pop-up.
- **✕** (tap twice) closes the console and ends screen sharing.
- **Projects** (second row) opens the projects picker; the name next to it shows which saved
  script is in the editor, marked *edited* when it has unsaved changes. **Save** keeps the editor
  as the script's next version. See [Projects and versions](#projects-and-versions).

Drag the floating icon somewhere your script does not look: it is part of the screen, so a script
reading pixels under it sees the icon, not the app. (Taps are fine — the icon steps aside for a
script's tap.) While a script runs the screen is kept awake.

### Projects and versions

Keep your scripts in **projects** (one per game or task). Each script keeps every **version** you
save, numbered v1, v2, v3…; a saved version never changes, so you can always go back — unless you
link it to a text file (below).

**In the app** — tap **Projects** on the main screen:

- **+ New project**, then **+ New script**: name it and paste the code (the clipboard is filled in).
- Open a script to see its versions. **+ New version** saves new code, with an optional note.
  Tap a version to view or copy its code, add a note, delete it, or choose it for Play.
- **▶ Play** puts the script into the console (starting the console if needed) and steps back:
  open your game, tap the floating icon and press **Run**. Play uses the newest version unless you
  chose another one.
- Hold a project or script to rename or delete it.
- A script shared to the app can be saved straight into a project with **Save to project**; if
  the project already has a script with the same name, it becomes that script's next version.

**Text files** — keep a script in a `.txt` file (edited in any text editor, or synced from a
computer) and link it to a version:

- **From .txt** in a project creates a script from a file; in a script, it adds a new version from
  a file. Tap a version → **Link a .txt file** to link an existing version.
- A linked version (🔗) reads its file every time it is played, opened or run, so edits to the file
  are used from the next run without saving anything. If the file cannot be read (moved, deleted),
  the last copy read is used and the log says so.
- **Unlink the file** freezes the version with the code it has at that moment.
- Some places (for example a few cloud apps) only allow a one-time copy, not a lasting link; the
  app then copies the file and says so.

**In the console**, without leaving your game — tap **Projects**:

- **⤓ Import a script from a .txt file** is at the very top. Pick the file, then tap the project to
  save it in (or type a new project's name and tap **Create & save**). The new script opens in the
  editor right away, ready to run. **✕ Cancel** stops the import.
- **Recently run** scripts come next; tap **▶ Run** on any script or version to load it and
  run it at once.
- Tap a project, then a script, to see its versions; tap a version to open it in the editor.
- Projects, scripts and versions are listed newest first (the most recently saved at the top).
  The small **↓ Newest** button at the top right of the list turns the order around to **↑ Oldest**
  first, and back; the console remembers your choice.
- Change the script in the editor and tap **Save** to add a new version. A script that is not in
  a project yet: tap **Save**, pick a project, type a name and tap **Save here**.
- At the top of a script's versions, **New version from a .txt file** adds a version from a text
  file (and at the top of a project, **New script from a .txt file** adds a script there). The
  console steps aside for Android's file picker and comes back with the new script or version open
  in the editor; the file stays linked, as below. If the editor holds changes that are not saved,
  they are kept and the import is shown in the list instead.
- Loading another script never silently throws away unsaved changes: the first tap warns, a
  second tap replaces them.

Scripts are stored on the phone only, inside the app. Uninstalling the app deletes them; updating
it keeps them.

### Touch lock

While a script runs, your touches on the screen are ignored, so a stray tap cannot disturb it. Only
the floating icon still works: **tap** it to open the console (with **Stop**), **hold** it to stop
the script. Touching anywhere else does nothing; the icon shrinks for a moment to show where to go.
The script's own clicks and swipes go through as usual: the lock steps aside for them (once for a
quick series of clicks, not for each one) and comes back 0.4 s after the last. The status bar, Home
and Back are not blocked.

The **lock** button in the console's second row switches it off and on: a gold lock in a gold glow
means locked, a plain open lock means unlocked. It works at once, also in the middle of a run, and
stays that way for the runs after it (it is on at first). Touches on the screen never unlock it, and
without a running script nothing is blocked.

### When the app under a script stops answering

Android shows a message, "… isn't responding", with **Wait** and a button that closes the app, when
the app on screen has not answered a touch for 5 seconds (a game that hangs while it loads, for
example). A script that runs unattended cannot answer it, and a script tap that happens to land on
the closing button would end the app. So while a script runs, RPA Console:

- notices the message: right before each touch of the script it checks whether the screen has
  just gone dim all over, as it does behind that message, and then reads the screen picture
  first; it also reads it when the screen stands still, and every 10 seconds for a while after a
  touch;
- holds the script's touches for as long as it is up;
- presses **Wait** for you, so the app stays open and the script goes on;
- writes to the Log tab what happened and which touches came before it (the message is about one
  of them: Android shows it 5 seconds or more after the touch that got no answer), for example
  `The script's touches before it: tap at (700, 2102) 5.6 s earlier.`

**When the app under a script stops answering** on the main screen turns the pressing off (it is on
by default): the message then stays until you answer it, and the script's touches are still held
meanwhile. Wait is pressed at most 10 times in one run; an app that still does not answer is left
to you.

The message comes from the app's side: RPA Console cannot make an app answer faster, it only sends
the touches. If the log shows the same touch each time, give the app more time around that touch in
the script (a longer wait after the button that starts loading, and no second tap while it loads).
The message is recognised in English and in other languages written in Latin letters.

### Notifications and pop-ups while a script runs

**Notifications and pop-ups while a script runs** on the main screen (off by default) puts the phone in
Android's **Do Not Disturb** for as long as a script runs, with nothing let through: no
notification pops up at the top of the screen (where it could catch one of the script's taps),
sounds or vibrates; none shows in the status bar or the notification shade; calls and alarms do not
ring or cover the screen. The game's own sound keeps playing. When the script ends, Do Not Disturb
goes back to exactly how you had it, and the notifications that came meanwhile are there. The Log
tab says when it goes on and when it is back.

The first time you switch it on, Android's **Do Not Disturb access** page opens: find RPA Console
and switch it on. If the access is missing when a script
starts, the script runs anyway and the Log tab says why notifications were not blocked.

Some messages are not notifications but **windows the phone itself puts over the game**, such as
*Less than 10% of battery remaining*. No app can stop the phone from opening them, so with this
option on they are closed as soon as they show, usually within a second or two:

- the script's touches wait, so none of them can land on the window;
- the button that changes nothing is pressed (*Got it*, *Cancel*, *Not now*), never the one that
  does something (*Battery saver*, *OK*);
- the Log tab says what the window said and what was pressed, and the script goes on.

On Xiaomi, Redmi and POCO phones all such windows look alike (a card with a grey button on the left
and a blue one on the right), and are recognised by that, in any language. On other phones the
well-known ones are recognised by their words, in English: low battery, a system update, an app that
keeps stopping, no internet access, storage running out. Windows of the game itself are left to the
script. If a window does not close, or after 40 of them in one run, it is left to you. A script that
is meant to answer such windows itself needs this option off.

Calls do not ring while a script runs with this on, and an alarm set for that time does not go
off. If the app is closed while a script runs, the phone stays in Do Not Disturb until RPA Console
opens again (or until you switch Do Not Disturb off in the quick settings): it then puts your own
setting back by itself.

### Notification text while the console is open

From Android 15 on, the phone hides what other apps' notifications say (*You have a new message*)
for as long as an app can see the whole screen. The console can from its start until you close it,
also while no script runs. With **Notification text while the console is open** on the main screen
(on by default, Android 15 and later) notifications stay readable.

It needs the same one-time setup as
[Touch control that switches itself back on](#touch-control-that-switches-itself-back-on). When the
console starts, RPA Console switches on the phone's developer option *Disable screen share
protections* and puts it back about eight seconds later, because Android looks at it only at that
moment: screen sharing by any other app stays protected. If you have switched that option on
yourself, it is left as it is; that also works without the setup.

If the notification shade is open while a script takes screenshots or the screen is recorded, the
text is in those pictures too. While a script runs with
[Notifications and pop-ups while a script runs](#notifications-and-pop-ups-while-a-script-runs) on,
notifications do not show at all.

### Screen recording

On the main screen, **Screen recording** can record the screen automatically into a video, saved
in your gallery under **Movies → RPA Console** like any other video:

- **Each run** — every script run gets its own video, from when the console folds away until just
  after the script ends.
- **Whole time** — one video from **Start console** until the console is closed.

**Save as** chooses what a recording makes:

- **Video** — as above, in **Movies → RPA Console**.
- **Screenshots** — a picture of the screen at a fixed interval instead of a video: pick **1 s**,
  **5 s**, **10 s** or **30 s**, or **Other…** to type any time from 0.5 to 3600 seconds. Each
  recording (each run, or the whole time) gets its own folder in your gallery, under
  **Pictures → RPA Console**, with the pictures numbered in order (`0001 10.58.04.jpg`, …).

Scripts run normally while recording: the recording reuses the screen share the console already has,
and on Android 10 and later each frame goes to the video without being copied; a screenshot is
copied in a few milliseconds and saved in the background. Videos have no sound. On Android 8 and 9
the app asks once for storage access to save videos and screenshots.

### Script speed

Scripts written for Macrorify often measure time by counting loop rounds, so they depend on how
long a round takes there. The interpreter here is several times faster, so by default each look at
the live screen (`Color.get`, `Color.getAll`, `getColors`) is paced to take about 25 ms, roughly
what a screenshot costs in Macrorify. Text reads are not paced. Choose **Maximum** on the main screen to remove that pacing
for scripts written for this app, and for scripts that time themselves with `Sys.elapsedTime()`
rather than by counting rounds. Reads from a `Cache.screen()` snapshot are never paced.

### Battery and speed

The console stays light while it waits: the screen mirror rests whenever no script runs and nothing
is recorded (Android then does not draw the screen a second time for it), and a script reads the
newest frame only when it looks at the screen, not every frame the display shows. The text reader
loads only when a script that reads text runs. On-screen text a script
updates in a loop is redrawn only when it actually changes.

### If something does not work

- **No floating icon after Start** — check that "Display over other apps" is on. On Xiaomi, Redmi
  and POCO phones also allow *Display pop-up windows while running in the background* (App info →
  Other permissions).
- **The floating icon is orange** — Touch control is not working, so scripts could not click. Tap
  the icon, then the status line, and switch *RPA Console touch control* on (or off and on again if
  it already shows as on). The icon turns back to normal at once. To stop doing that by hand, see
  [Touch control that switches itself back on](#touch-control-that-switches-itself-back-on).
- **The console closed by itself** — Android ended the screen sharing (for example when the phone
  was locked, on Android 15 and later, or when sharing was stopped from the status bar). Press
  Start console again. The recording indicator in the status bar is normal while the console runs.
- **Android says the app "isn't responding" while a script runs** — see
  [When the app under a script stops answering](#when-the-app-under-a-script-stops-answering).
- **Notifications still pop up while a script runs** — switch **Notifications and pop-ups while a script runs**
  on, and give RPA Console Do Not Disturb access; see
  [Notifications and pop-ups while a script runs](#notifications-and-pop-ups-while-a-script-runs).
- **Notifications only say "You have a new message" while the console is open** — see
  [Notification text while the console is open](#notification-text-while-the-console-is-open).
- **A script reads wrong colours** — something is covering that part of the screen: the floating
  icon, the console, or a label the script drew itself.

## Script language

```
// variables, functions, arrays
var points = [];
fun add(x, y) { points.push(Point(x, y)); }
add(540, 1200);

// a label you can tap to start and stop
var button = OnScreenText(40, 200);
button.setTextSize(22); button.setText(" START "); button.clickable(true); button.show();

var on = false;
while (true) {
  if (button.getClickState() == 1) { on = !on; }
  if (on) {
    var c = Color.get(points[0]);
    if (c != null and c.red() > 200) { click(points[0], CParam(1, 40, 0, 50)); }
  }
  wait(50);
}
```

Language: `var`, `fun`, `if`/`else`, `while`, `for`, `do … while`, `for (var x : array)`, `break`,
`continue`, `return`, `and`/`or`/`!` (also `&&`/`||`), `? :`, `+= -= *= /= %=`, `++ --`, lambdas
(`(a, b) => a + b`), classes (`class`, `init`, `this`, `static`), `//` and `/* */` comments.
Numbers are floating point (`7 / 2` is `3.5`); only `null` and `false` are falsy.

| | |
| --- | --- |
| Screen | `Color.get(point)`, `Color.getAll(points \| region)`, `color.red()/green()/blue()/alpha()`, `color.isSame(other)`, `Color("#RRGGBB")`, `Cache.screen()/screenRefresh()/screenOff()`, `Env.deviceW()/deviceH()` |
| Touch | `click(point, repeat \| CParam)`, `CParam(repeat, hold, delay, waitNext, random)` and `CParam.hold(40).waitNext(50)`, `swipe(points, repeat \| SParam)`, `Touch.down/move/up` |
| Text on screen | `OnScreenText(x, y, w, h)` with `setText`, `setTextSize`, `setTextColor`, `setBackgroundColor`, `clickable`, `show`, `hidden`, `off`, `getClickState`; `region.highlight(color)` |
| Screenshots | `screenshot()` saves the whole screen, `screenshot("name")` with a name of your own, `Region(x, y, w, h).screenshot("name")` only that part. Pictures go to the gallery under **Pictures → RPA Console → Screenshots** (PNG, or JPEG when the name ends in `.jpg`); each call returns where it went, or `null` if it could not be saved. `ScreenCapture.stop()` / `isRunning()` from Macrorify are accepted (the screen is only captured while a script reads it, so there is nothing to stop) |
| Reading text | `Region(x, y, w, h).readAsString(tparam)`, `readAsNumber(tparam, default)`, `read(tparam)`; `TParam.whitelist("0123456789")`, `.blacklist`, `.scale`, `.segMode` |
| Values | `Point(x, y)` (`getX`, `getY`, `offset`), `Region` (`getX/Y/W/H`, `getMiddlePoint`), arrays (`push`, `pop`, `removeAt`, `size`, …), strings (`charAt`, `length`, `subString`, `indexOf`, `split`, `replace`, …), `Map()` |
| Helpers | `wait(ms)`, `print(...)`, `Math.*`, `Num.parse`, `Str.format/join`, `Sys.toast/stop/currentTime/elapsedTime`, `Stopwatch`, `Clipboard` |

Not supported: image templates (`Template`, `Region.find/click("name")`), settings screens, files.
Scripts that use them get a clear error naming the missing feature.

Coordinates are real screen pixels, as in Macrorify when the macro and the device have the same
resolution.

A screenshot is what the script sees at that moment (the `Cache.screen()` snapshot while it is on),
floating icon and on-screen text included. The script only waits the few milliseconds it takes to
copy the pixels; the picture is written in the background.

## Build from source

```
./gradlew :engine:test          # interpreter tests (plain JVM)
./gradlew :app:testReleaseUnitTest  # script library tests (plain JVM)
./gradlew :app:assembleRelease  # APK in app/build/outputs/apk/release/
```

Needs JDK 17+ and the Android SDK (platform 35). The project has two modules:

- `engine/` — the script interpreter, pure Kotlin with no Android dependencies. Scripts are
  compiled to a tree with variables resolved to slots, so pixel-heavy loops stay fast. Its tests
  include a differential test that runs scripts both in the interpreter and, transpiled, in
  Node.js, and requires identical behaviour.
- `app/` — the Android app: screen mirror (MediaProjection), touch injection (accessibility
  gestures), overlays, OCR (ML Kit's bundled on-device model) and the floating console.

CI (`.github/workflows/build.yml`) builds the APK, runs the tests and, for every pull request,
drives the built APK end to end on emulators running Android 10, 12, 14, 15 and 16
(`tools/e2e/run_e2e.py`). Every run keeps the APK as a workflow artifact.

Releases: when a pull request is merged into `main`, CI builds and unit-tests it again and publishes
the APK as release `v<version>` (the emulator run already passed on the pull request), where the
version is `rpaVersionName` in `gradle.properties` — once per version, so raise that number to
publish the next one. Pushing a tag such as `v1.1.0` publishes that version as well. The download
link at the top of this page always points at the newest release.

### Signing

Builds are signed with `keystore/rpa-console.jks`, whose password is in `app/build.gradle.kts`.
That key is public on purpose, so that anyone's build installs over anyone else's. It also means an
APK signed with it is not proof of where it came from: install builds only from a source you trust.
To sign with a private key, set `RPA_KEYSTORE_FILE`, `RPA_KEYSTORE_PASSWORD`, `RPA_KEY_ALIAS` and
`RPA_KEY_PASSWORD` when building (existing installs must be uninstalled once when the key changes).

Script output is also written to logcat under the tag `RpaScript` (`adb logcat -s RpaScript`).

## Licence

[MIT](LICENSE). Text recognition uses Google's ML Kit, which is included as a library under
Google's own terms; everything else in the app is this repository's code.
