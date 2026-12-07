package com.rpa.engine

/**
 * Everything a script can do to the outside world. The Android app implements this with the real
 * screen, touch injection and overlays; tests implement it with a fake screen.
 *
 * Calls arrive on the script thread and may block. Implementations throw [StopSignal] when the
 * thread is interrupted, and [ScriptError] with a user-facing message when something the script
 * asked for is not available (for example clicks without the accessibility service).
 */
interface ScriptHost {
    fun screenWidth(): Int
    fun screenHeight(): Int

    /**
     * Reads the colour of [count] points into [out] as 0xAARRGGBB. Points outside the screen get 0
     * (a real pixel always has a non-zero alpha). Returns false when no screen image is available.
     */
    fun readPixels(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean

    /** Reads a rectangle row by row into [out] (size w*h). Returns false when no image is available. */
    fun readRect(x: Int, y: Int, w: Int, h: Int, out: IntArray): Boolean

    /**
     * While enabled, every read uses one frozen screenshot (taken at the first read after enabling)
     * instead of the live screen.
     */
    fun setScreenCache(enabled: Boolean)

    /** Press at a point for [holdMs] and release; returns when the touch has been delivered. */
    fun tap(x: Int, y: Int, holdMs: Long)

    /** Drag through the given points over [durationMs]. */
    fun swipe(xs: IntArray, ys: IntArray, count: Int, durationMs: Long)

    fun sleep(ms: Long)

    /** Recognise text inside a rectangle. Returns null when recognition could not run. */
    fun recognizeText(x: Int, y: Int, w: Int, h: Int, scale: Double): List<OcrBlock>?

    /** Append a line to the console log. */
    fun log(text: String)
    fun toast(text: String)
    fun vibrate(ms: Long)
    fun beep()

    fun newOverlay(): Overlay

    /** Draw a rectangle outline over the screen (debug aid); [highlightOff] removes all of them. */
    fun highlight(x: Int, y: Int, w: Int, h: Int, argb: Int, strokeWidth: Int)
    fun highlightOff()

    fun clipboardGet(): String?
    fun clipboardSet(text: String)

    /**
     * Saves the rectangle [x], [y], [w], [h] of the screen as a picture, named [name] (null: named
     * by the time). Returns where it goes, for the script to print, or null when it could not be
     * saved. The script does not wait for the picture to be written.
     */
    fun saveScreenshot(x: Int, y: Int, w: Int, h: Int, name: String?): String? =
        throw ScriptError("Screenshots cannot be saved here")
}

/** A piece of text drawn over the screen (the script's `OnScreenText`). */
interface Overlay {
    /** Show the overlay, or update it if it is already showing. */
    fun apply(spec: OverlaySpec)
    fun remove()

    /** True once after the user tapped the overlay; reading it clears the flag. */
    fun takeClick(): Boolean
}

data class OverlaySpec(
    val x: Int,
    val y: Int,
    /** -1 sizes the overlay to its text. */
    val w: Int,
    val h: Int,
    val text: String,
    val textSizeDp: Float,
    val textColor: Int,
    val backgroundColor: Int,
    val clickable: Boolean,
    val hidden: Boolean,
    val fullscreen: Boolean,
)

class OcrWord(val text: String, val x: Int, val y: Int, val w: Int, val h: Int)
class OcrLine(val text: String, val x: Int, val y: Int, val w: Int, val h: Int, val words: List<OcrWord>)
class OcrBlock(val text: String, val x: Int, val y: Int, val w: Int, val h: Int, val lines: List<OcrLine>)
