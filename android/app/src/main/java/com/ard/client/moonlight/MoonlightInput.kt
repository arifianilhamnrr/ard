package com.ard.client.moonlight

import com.ard.client.gesture.Keys
import com.ard.client.gesture.MouseButton
import com.ard.client.session.RemoteInput
import com.ard.client.session.asciiToKey

/** Fractional remainder carry, so slow motions are not rounded away. */
class Accumulator {
    private var rest = 0f
    fun take(value: Float): Int {
        rest += value
        val whole = rest.toInt()
        rest -= whole
        return whole
    }
}

/** Sends input to Sunshine. [size] is the streamed picture, which absolute positions refer to. */
class MoonlightInput(private val size: () -> Pair<Int, Int>) : RemoteInput {
    private val moveX = Accumulator()
    private val moveY = Accumulator()
    private val wheelY = Accumulator()
    private val wheelX = Accumulator()
    private var modifiers = 0

    override fun pointerAbs(x: Float, y: Float) {
        val (w, h) = size()
        if (w <= 0 || h <= 0) return
        MoonlightBridge.nativeMousePosition((x * w).toInt().coerceIn(0, w - 1), (y * h).toInt().coerceIn(0, h - 1), w, h)
    }

    override fun pointerRel(dx: Float, dy: Float) {
        val x = moveX.take(dx)
        val y = moveY.take(dy)
        if (x != 0 || y != 0) MoonlightBridge.nativeMouseMove(x, y)
    }

    override fun mouseButton(button: MouseButton, down: Boolean, dragStart: Boolean) {
        val code = when (button) {
            MouseButton.LEFT -> 1
            MouseButton.MIDDLE -> 2
            MouseButton.RIGHT -> 3
        }
        MoonlightBridge.nativeMouseButton(code, down)
    }

    override fun scroll(dx: Float, dy: Float) {
        // GameStream wheel units: 120 per notch, positive is up / right.
        val v = wheelY.take(-dy * WHEEL_PER_UNIT)
        val h = wheelX.take(dx * WHEEL_PER_UNIT)
        if (v != 0 || h != 0) MoonlightBridge.nativeScroll(v, h)
    }

    override fun key(code: Int, down: Boolean) {
        val flag = when (code) {
            Keys.LEFT_SHIFT, 54 -> 0x01
            Keys.LEFT_CTRL, 97 -> 0x02
            Keys.LEFT_ALT, 100 -> 0x04
            Keys.LEFT_META, 126 -> 0x08
            else -> 0
        }
        if (down) modifiers = modifiers or flag
        val vk = evdevToVirtualKey(code)
        if (vk != null) {
            // Moonlight clients set the high byte 0x80 on every key code.
            MoonlightBridge.nativeKey(0x8000 or vk, down, modifiers)
        }
        if (!down) modifiers = modifiers and flag.inv()
    }

    override fun typeText(text: String) {
        val pending = StringBuilder()
        fun flush() {
            if (pending.isNotEmpty()) MoonlightBridge.nativeText(pending.toString())
            pending.clear()
        }
        for (ch in text) {
            if (ch == '\n' || ch == '\t') {
                flush()
                val code = if (ch == '\n') Keys.ENTER else Keys.TAB
                key(code, true)
                key(code, false)
            } else {
                pending.append(ch)
            }
        }
        flush()
    }

    companion object {
        private const val WHEEL_PER_UNIT = 12f

        /** Linux evdev code to Windows virtual-key code. */
        fun evdevToVirtualKey(code: Int): Int? {
            SPECIAL[code]?.let { return it }
            // Letters and digits share their virtual-key value with upper-case ASCII.
            for (ch in "ABCDEFGHIJKLMNOPQRSTUVWXYZ1234567890") {
                if (asciiToKey(ch.lowercaseChar())?.first == code) return ch.code
            }
            return null
        }

        private val SPECIAL: Map<Int, Int> = buildMap {
            put(1, 0x1B) // Esc
            put(12, 0xBD); put(13, 0xBB); put(14, 0x08); put(15, 0x09)
            put(26, 0xDB); put(27, 0xDD); put(28, 0x0D); put(29, 0xA2)
            put(39, 0xBA); put(40, 0xDE); put(41, 0xC0); put(42, 0xA0); put(43, 0xDC)
            put(51, 0xBC); put(52, 0xBE); put(53, 0xBF); put(54, 0xA1)
            put(56, 0xA4); put(57, 0x20); put(58, 0x14)
            for (i in 0 until 10) put(59 + i, 0x70 + i) // F1..F10
            put(87, 0x7A); put(88, 0x7B)
            put(97, 0xA3); put(100, 0xA5)
            put(102, 0x24); put(103, 0x26); put(104, 0x21); put(105, 0x25); put(106, 0x27)
            put(107, 0x23); put(108, 0x28); put(109, 0x22); put(110, 0x2D); put(111, 0x2E)
            put(125, 0x5B); put(126, 0x5C)
        }
    }
}
