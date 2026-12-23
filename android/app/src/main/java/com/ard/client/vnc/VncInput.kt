package com.ard.client.vnc

import com.ard.client.gesture.Keys
import com.ard.client.gesture.MouseButton
import com.ard.client.session.RemoteInput
import com.ard.client.session.asciiToKey

/** Which X11 keysym the server treats as the Mac's Command key. Servers differ, so it is a setting. */
enum class CommandKey(val id: String, val title: String, val command: Int, val option: Int) {
    ALT("alt", "Alt", command = 0xffe9, option = 0xffe7),
    META("meta", "Meta", command = 0xffe7, option = 0xffe9),
    SUPER("super", "Super", command = 0xffeb, option = 0xffe9),
    ;

    companion object {
        fun byId(id: String) = entries.firstOrNull { it.id == id } ?: ALT
    }
}

/** Translates tablet input into RFB pointer and key events. */
class VncInput(private val client: () -> RfbClient?, private val commandKey: CommandKey) : RemoteInput {
    private var x = 0f
    private var y = 0f
    private var buttons = 0
    private var wheelX = 0f
    private var wheelY = 0f
    private var shift = false

    override fun pointerAbs(x: Float, y: Float) {
        val c = client() ?: return
        // 0..1 covers the whole picture, so scale by its size and clamp the far edge.
        this.x = (x * c.width).coerceIn(0f, (c.width - 1).toFloat())
        this.y = (y * c.height).coerceIn(0f, (c.height - 1).toFloat())
        send(c)
    }

    override fun pointerRel(dx: Float, dy: Float) {
        val c = client() ?: return
        x = (x + dx).coerceIn(0f, (c.width - 1).toFloat())
        y = (y + dy).coerceIn(0f, (c.height - 1).toFloat())
        send(c)
    }

    override fun mouseButton(button: MouseButton, down: Boolean, dragStart: Boolean) {
        val bit = when (button) {
            MouseButton.LEFT -> 1
            MouseButton.MIDDLE -> 2
            MouseButton.RIGHT -> 4
        }
        buttons = if (down) buttons or bit else buttons and bit.inv()
        client()?.let(::send)
    }

    override fun scroll(dx: Float, dy: Float) {
        // RFB only has wheel clicks, so collect motion until it is worth one.
        val c = client() ?: return
        wheelY = notches(c, wheelY + dy, negative = 8, positive = 16)
        wheelX = notches(c, wheelX + dx, negative = 32, positive = 64)
    }

    private fun notches(c: RfbClient, total: Float, negative: Int, positive: Int): Float {
        var rest = total
        var sent = 0
        while (kotlin.math.abs(rest) >= SCROLL_NOTCH && sent < 12) {
            val bit = if (rest > 0) positive else negative
            c.pointer(x.toInt(), y.toInt(), buttons or bit)
            c.pointer(x.toInt(), y.toInt(), buttons)
            rest -= if (rest > 0) SCROLL_NOTCH else -SCROLL_NOTCH
            sent++
        }
        return rest
    }

    private fun send(c: RfbClient) = c.pointer(x.toInt(), y.toInt(), buttons)

    override fun key(code: Int, down: Boolean) {
        if (code == Keys.LEFT_SHIFT || code == 54) shift = down
        val keysym = keysym(code) ?: return
        client()?.key(keysym, down)
    }

    override fun typeText(text: String) {
        val c = client() ?: return
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            i += Character.charCount(codePoint)
            val needsShift = codePoint < 128 && asciiToKey(codePoint.toChar())?.second == true
            val keysym = when {
                codePoint == '\n'.code -> 0xff0d
                codePoint == '\t'.code -> 0xff09
                codePoint in 0x20..0xff -> codePoint
                else -> 0x01000000 or codePoint
            }
            if (needsShift) c.key(0xffe1, true)
            c.key(keysym, true)
            c.key(keysym, false)
            if (needsShift) c.key(0xffe1, false)
        }
    }

    fun keysym(code: Int): Int? {
        SPECIAL[code]?.let { return it }
        return when (code) {
            Keys.LEFT_META, 126 -> commandKey.command
            Keys.LEFT_ALT, 100 -> commandKey.option
            else -> {
                val table = if (shift) SHIFTED else PLAIN
                table.firstOrNull { asciiToKey(it)?.first == code }?.code
            }
        }
    }

    companion object {
        private const val SCROLL_NOTCH = 10f
        private const val PLAIN = "1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./"
        private const val SHIFTED = "!@#\$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>?"

        private val SPECIAL: Map<Int, Int> = buildMap {
            put(Keys.ESC, 0xff1b); put(Keys.BACKSPACE, 0xff08); put(Keys.TAB, 0xff09); put(Keys.ENTER, 0xff0d)
            put(Keys.SPACE, 0x20); put(Keys.LEFT_CTRL, 0xffe3); put(97, 0xffe4)
            put(Keys.LEFT_SHIFT, 0xffe1); put(54, 0xffe2); put(58, 0xffe5)
            for (i in 0 until 10) put(59 + i, 0xffbe + i) // F1..F10
            put(87, 0xffc8); put(88, 0xffc9)
            put(102, 0xff50); put(Keys.UP, 0xff52); put(104, 0xff55); put(Keys.LEFT, 0xff51)
            put(Keys.RIGHT, 0xff53); put(107, 0xff57); put(Keys.DOWN, 0xff54); put(109, 0xff56)
            put(110, 0xff63); put(111, 0xffff)
        }
    }
}
