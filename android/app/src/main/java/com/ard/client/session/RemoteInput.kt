package com.ard.client.session

import com.ard.client.gesture.Keys
import com.ard.client.gesture.MouseButton

/** The input side of a remote session. Each protocol translates these into its own wire format. */
interface RemoteInput {
    /** Absolute pointer position, 0..1 across the remote picture. */
    fun pointerAbs(x: Float, y: Float)

    /** Relative pointer motion in tablet pixels. */
    fun pointerRel(dx: Float, dy: Float)

    /** [dragStart] marks a press that begins a drag and must not be counted as a double click. */
    fun mouseButton(button: MouseButton, down: Boolean, dragStart: Boolean = false)

    /** Positive [dy] scrolls down and positive [dx] scrolls right; about 10 units per wheel notch. */
    fun scroll(dx: Float, dy: Float)

    /** [code] is a Linux evdev key code. */
    fun key(code: Int, down: Boolean)

    /** Text committed by the soft keyboard. */
    fun typeText(text: String) {
        text.forEach { ch ->
            val (code, shift) = asciiToKey(ch) ?: return@forEach
            if (shift) key(Keys.LEFT_SHIFT, true)
            key(code, true)
            key(code, false)
            if (shift) key(Keys.LEFT_SHIFT, false)
        }
    }
}

/** US-layout ASCII to (evdev code, needs Shift). */
fun asciiToKey(ch: Char): Pair<Int, Boolean>? {
    val plain = "1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./"
    val shifted = "!@#\$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>?"
    val codes = intArrayOf(
        2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13,
        16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27,
        30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 43,
        44, 45, 46, 47, 48, 49, 50, 51, 52, 53,
    )
    return when (ch) {
        ' ' -> Keys.SPACE to false
        '\n' -> Keys.ENTER to false
        '\t' -> Keys.TAB to false
        else -> {
            val i = plain.indexOf(ch)
            if (i >= 0) return codes[i] to false
            val j = shifted.indexOf(ch)
            if (j >= 0) codes[j] to true else null
        }
    }
}
