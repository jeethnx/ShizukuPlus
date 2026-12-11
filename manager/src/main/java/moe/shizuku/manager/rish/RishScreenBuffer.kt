package moe.shizuku.manager.rish

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan

/**
 * Lightweight VT100/ANSI terminal screen & scrollback emulator.
 * Properly handles \r, \n, \b, \t, CSI cursor movement (A/B/C/D/G/H/f),
 * erase sequences (K/J/P/@), SGR colors (16/256/truecolor), and tracks exact cursor position
 * so the blinking cursor renders directly inside the terminal.
 */
class RishScreenBuffer(
    private var maxScrollback: Int = 1500
) {
    private data class Cell(
        var ch: Char = ' ',
        var fg: Int = COLOR_DEFAULT,
        var bg: Int = COLOR_DEFAULT,
        var flags: Int = 0
    )

    private class Line {
        val cells = ArrayList<Cell>(80)

        fun ensureSize(size: Int) {
            while (cells.size < size) cells.add(Cell())
        }

        fun setChar(col: Int, ch: Char, fg: Int, bg: Int, flags: Int) {
            ensureSize(col + 1)
            val c = cells[col]
            c.ch = ch
            c.fg = fg
            c.bg = bg
            c.flags = flags
        }

        fun clearFrom(col: Int) {
            if (col < cells.size) {
                cells.subList(col, cells.size).clear()
            }
        }

        fun clearTo(col: Int) {
            val end = col.coerceAtMost(cells.size - 1)
            for (i in 0..end) {
                cells[i].ch = ' '
                cells[i].fg = COLOR_DEFAULT
                cells[i].bg = COLOR_DEFAULT
                cells[i].flags = 0
            }
        }

        fun clearAll() {
            cells.clear()
        }

        fun deleteChars(col: Int, count: Int) {
            if (col >= cells.size) return
            val end = (col + count).coerceAtMost(cells.size)
            cells.subList(col, end).clear()
        }

        fun insertBlanks(col: Int, count: Int) {
            ensureSize(col)
            repeat(count) {
                cells.add(col, Cell())
            }
        }
    }

    companion object {
        private const val COLOR_DEFAULT = Int.MIN_VALUE
        private const val FLAG_BOLD = 1
        private const val FLAG_UNDERLINE = 2
        private const val FLAG_INVERSE = 4

        private val DARK_STANDARD = intArrayOf(
            Color.parseColor("#545B66"),
            Color.parseColor("#FF6B6B"),
            Color.parseColor("#69DB7C"),
            Color.parseColor("#FFD43B"),
            Color.parseColor("#74C0FC"),
            Color.parseColor("#DA77F2"),
            Color.parseColor("#66D9E8"),
            Color.parseColor("#E9ECEF")
        )
        private val DARK_BRIGHT = intArrayOf(
            Color.parseColor("#868E96"),
            Color.parseColor("#FF8787"),
            Color.parseColor("#8CE99A"),
            Color.parseColor("#FFE066"),
            Color.parseColor("#A5D8FF"),
            Color.parseColor("#E599F7"),
            Color.parseColor("#99E9F2"),
            Color.parseColor("#FFFFFF")
        )
        private val LIGHT_STANDARD = intArrayOf(
            Color.parseColor("#212529"),
            Color.parseColor("#C92A2A"),
            Color.parseColor("#2B8A3E"),
            Color.parseColor("#B07600"),
            Color.parseColor("#1864AB"),
            Color.parseColor("#862E9C"),
            Color.parseColor("#0B7285"),
            Color.parseColor("#495057")
        )
        private val LIGHT_BRIGHT = intArrayOf(
            Color.parseColor("#495057"),
            Color.parseColor("#E03131"),
            Color.parseColor("#2F9E44"),
            Color.parseColor("#C98A00"),
            Color.parseColor("#1C7ED6"),
            Color.parseColor("#9C36B5"),
            Color.parseColor("#0C8599"),
            Color.parseColor("#212529")
        )
    }

    private enum class ParseState { NORMAL, ESC, CSI, OSC, OSC_ESC, CHARSET }

    private val lock = Any()
    private val lines = ArrayList<Line>().apply { add(Line()) }
    private var cursorLine = 0
    private var cursorCol = 0
    private var viewportCols = 80
    private var viewportRows = 24

    private var curFg = COLOR_DEFAULT
    private var curBg = COLOR_DEFAULT
    private var curFlags = 0

    private var parseState = ParseState.NORMAL
    private val escParam = StringBuilder()

    var onOscSequence: ((String) -> Unit)? = null

    fun setViewportSize(cols: Int, rows: Int) = synchronized(lock) {
        viewportCols = cols.coerceIn(20, 300)
        viewportRows = rows.coerceIn(6, 120)
    }

    fun clear() = synchronized(lock) {
        lines.clear()
        lines.add(Line())
        cursorLine = 0
        cursorCol = 0
        parseState = ParseState.NORMAL
        escParam.clear()
    }

    fun feed(text: String) = synchronized(lock) {
        for (ch in text) {
            processChar(ch)
        }
        trimScrollback()
    }

    private fun processChar(ch: Char) {
        when (parseState) {
            ParseState.NORMAL -> {
                when (ch) {
                    '\u001B' -> {
                        parseState = ParseState.ESC
                        escParam.clear()
                    }
                    '\r' -> cursorCol = 0
                    '\n' -> newLine()
                    '\u0008' -> {
                        if (cursorCol > 0) cursorCol--
                    }
                    '\t' -> {
                        val nextTab = ((cursorCol / 8) + 1) * 8
                        val spaces = nextTab - cursorCol
                        repeat(spaces) { putPrintable(' ') }
                    }
                    '\u0007', '\u0000' -> Unit
                    else -> {
                        if (ch.code >= 0x20) {
                            putPrintable(ch)
                        }
                    }
                }
            }

            ParseState.ESC -> {
                when (ch) {
                    '[' -> {
                        parseState = ParseState.CSI
                        escParam.clear()
                    }
                    ']' -> {
                        parseState = ParseState.OSC
                        escParam.clear()
                    }
                    '(', ')', '*', '+' -> {
                        parseState = ParseState.CHARSET
                    }
                    'c' -> { // Full reset
                        clear()
                    }
                    else -> {
                        parseState = ParseState.NORMAL
                    }
                }
            }

            ParseState.CHARSET -> {
                parseState = ParseState.NORMAL
            }

            ParseState.OSC -> {
                when (ch) {
                    '\u0007' -> {
                        val payload = escParam.toString()
                        escParam.clear()
                        parseState = ParseState.NORMAL
                        if (payload.isNotEmpty()) onOscSequence?.invoke(payload)
                    }
                    '\u001B' -> parseState = ParseState.OSC_ESC
                    else -> {
                        if (escParam.length < 512) escParam.append(ch)
                    }
                }
            }

            ParseState.OSC_ESC -> {
                if (ch == '\\') {
                    val payload = escParam.toString()
                    escParam.clear()
                    parseState = ParseState.NORMAL
                    if (payload.isNotEmpty()) onOscSequence?.invoke(payload)
                } else {
                    parseState = ParseState.OSC
                }
            }

            ParseState.CSI -> {
                if (ch in '@'..'~') {
                    handleCsi(escParam.toString(), ch)
                    parseState = ParseState.NORMAL
                } else {
                    if (escParam.length < 64) escParam.append(ch)
                }
            }
        }
    }

    private fun ensureCurrentLine(): Line {
        while (cursorLine >= lines.size) {
            lines.add(Line())
        }
        return lines[cursorLine]
    }

    private fun newLine() {
        cursorLine++
        while (cursorLine >= lines.size) {
            lines.add(Line())
        }
    }

    private fun putPrintable(ch: Char) {
        val line = ensureCurrentLine()
        line.setChar(cursorCol, ch, curFg, curBg, curFlags)
        cursorCol++
    }

    private fun handleCsi(rawParams: String, cmd: Char) {
        val isPrivate = rawParams.startsWith("?")
        val clean = if (isPrivate) rawParams.substring(1) else rawParams
        val params = if (clean.isEmpty()) emptyList() else clean.split(";").map { it.toIntOrNull() ?: 0 }
        val p1 = params.getOrElse(0) { 0 }
        val p2 = params.getOrElse(1) { 0 }

        if (isPrivate) {
            // Private DEC modes (bracketed paste, alt screen, cursor visibility) — ignore cleanly
            return
        }

        when (cmd) {
            'm' -> handleSgr(params)
            'A' -> { // Cursor Up
                val n = if (p1 <= 0) 1 else p1
                cursorLine = (cursorLine - n).coerceAtLeast(0)
            }
            'B' -> { // Cursor Down
                val n = if (p1 <= 0) 1 else p1
                cursorLine += n
                ensureCurrentLine()
            }
            'C' -> { // Cursor Forward
                val n = if (p1 <= 0) 1 else p1
                cursorCol += n
            }
            'D' -> { // Cursor Back
                val n = if (p1 <= 0) 1 else p1
                cursorCol = (cursorCol - n).coerceAtLeast(0)
            }
            'G' -> { // Cursor Horizontal Absolute (1-based)
                cursorCol = ((if (p1 <= 0) 1 else p1) - 1).coerceAtLeast(0)
            }
            'H', 'f' -> { // Cursor Position (1-based row;col within visible screen)
                val row = ((if (p1 <= 0) 1 else p1) - 1).coerceAtLeast(0)
                val col = ((if (p2 <= 0) 1 else p2) - 1).coerceAtLeast(0)
                val screenTop = (lines.size - viewportRows).coerceAtLeast(0)
                cursorLine = screenTop + row
                cursorCol = col
                ensureCurrentLine()
            }
            'K' -> { // Erase in Line
                val line = ensureCurrentLine()
                when (p1) {
                    0 -> line.clearFrom(cursorCol)
                    1 -> line.clearTo(cursorCol)
                    2 -> line.clearAll()
                }
            }
            'J' -> { // Erase in Display
                when (p1) {
                    0 -> {
                        ensureCurrentLine().clearFrom(cursorCol)
                        if (cursorLine + 1 < lines.size) {
                            lines.subList(cursorLine + 1, lines.size).clear()
                        }
                    }
                    2, 3 -> {
                        clear()
                    }
                }
            }
            'P' -> { // Delete Characters
                val n = if (p1 <= 0) 1 else p1
                ensureCurrentLine().deleteChars(cursorCol, n)
            }
            '@' -> { // Insert Blank Characters
                val n = if (p1 <= 0) 1 else p1
                ensureCurrentLine().insertBlanks(cursorCol, n)
            }
        }
    }

    private fun handleSgr(params: List<Int>) {
        if (params.isEmpty()) {
            curFg = COLOR_DEFAULT
            curBg = COLOR_DEFAULT
            curFlags = 0
            return
        }
        var i = 0
        while (i < params.size) {
            when (val p = params[i]) {
                0 -> {
                    curFg = COLOR_DEFAULT
                    curBg = COLOR_DEFAULT
                    curFlags = 0
                }
                1 -> curFlags = curFlags or FLAG_BOLD
                4 -> curFlags = curFlags or FLAG_UNDERLINE
                7 -> curFlags = curFlags or FLAG_INVERSE
                22 -> curFlags = curFlags and FLAG_BOLD.inv()
                24 -> curFlags = curFlags and FLAG_UNDERLINE.inv()
                27 -> curFlags = curFlags and FLAG_INVERSE.inv()
                in 30..37 -> curFg = -(p - 30 + 1) // -1..-8 => standard palette
                39 -> curFg = COLOR_DEFAULT
                in 40..47 -> curBg = -(p - 40 + 1)
                49 -> curBg = COLOR_DEFAULT
                in 90..97 -> curFg = -(p - 90 + 9) // -9..-16 => bright palette
                in 100..107 -> curBg = -(p - 100 + 9)
                38 -> {
                    val res = parseExtended(params, i + 1)
                    if (res != null) {
                        curFg = res.first
                        i = res.second - 1
                    }
                }
                48 -> {
                    val res = parseExtended(params, i + 1)
                    if (res != null) {
                        curBg = res.first
                        i = res.second - 1
                    }
                }
            }
            i++
        }
    }

    private fun parseExtended(params: List<Int>, start: Int): Pair<Int, Int>? {
        if (start >= params.size) return null
        return when (params[start]) {
            5 -> {
                if (start + 1 >= params.size) null
                else xterm256(params[start + 1]) to (start + 2)
            }
            2 -> {
                if (start + 3 >= params.size) null
                else Color.rgb(
                    params[start + 1].coerceIn(0, 255),
                    params[start + 2].coerceIn(0, 255),
                    params[start + 3].coerceIn(0, 255)
                ) to (start + 4)
            }
            else -> null
        }
    }

    private fun xterm256(code: Int): Int {
        return when {
            code in 0..7 -> -(code + 1)
            code in 8..15 -> -(code + 1)
            code in 16..231 -> {
                val c = code - 16
                Color.rgb((c / 36) * 51, ((c / 6) % 6) * 51, (c % 6) * 51)
            }
            code in 232..255 -> {
                val v = 8 + (code - 232) * 10
                Color.rgb(v, v, v)
            }
            else -> COLOR_DEFAULT
        }
    }

    private fun resolveColor(encoded: Int, isDarkTheme: Boolean): Int? {
        if (encoded == COLOR_DEFAULT) return null
        if (encoded in -8..-1) {
            val idx = -encoded - 1
            return if (isDarkTheme) DARK_STANDARD[idx] else LIGHT_STANDARD[idx]
        }
        if (encoded in -16..-9) {
            val idx = -encoded - 9
            return if (isDarkTheme) DARK_BRIGHT[idx] else LIGHT_BRIGHT[idx]
        }
        return encoded
    }

    private fun trimScrollback() {
        val excess = lines.size - maxScrollback
        if (excess > 0) {
            lines.subList(0, excess).clear()
            cursorLine = (cursorLine - excess).coerceAtLeast(0)
        }
    }

    fun getPlainText(): String = synchronized(lock) {
        buildString {
            lines.forEachIndexed { idx, line ->
                for (c in line.cells) append(c.ch)
                if (idx < lines.lastIndex) append('\n')
            }
        }
    }

    fun render(
        isDarkTheme: Boolean,
        defaultFg: Int,
        defaultBg: Int,
        cursorBgColor: Int,
        cursorFgColor: Int,
        showCursor: Boolean
    ): SpannableStringBuilder = synchronized(lock) {
        val out = SpannableStringBuilder()
        val lastLineIndex = lines.lastIndex

        for (lineIdx in 0..lastLineIndex) {
            val line = lines[lineIdx]
            val isCursorRow = showCursor && lineIdx == cursorLine
            val renderLen = if (isCursorRow) maxOf(line.cells.size, cursorCol + 1) else line.cells.size

            var col = 0
            while (col < renderLen) {
                val isCursorCell = isCursorRow && col == cursorCol
                val cell = if (col < line.cells.size) line.cells[col] else null

                if (isCursorCell) {
                    val start = out.length
                    out.append(cell?.ch ?: ' ')
                    out.setSpan(BackgroundColorSpan(cursorBgColor), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(cursorFgColor), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    col++
                    continue
                }

                // Batch adjacent cells with identical styling for fast Spannable construction
                val fg0 = cell?.fg ?: COLOR_DEFAULT
                val bg0 = cell?.bg ?: COLOR_DEFAULT
                val fl0 = cell?.flags ?: 0
                val startOffset = out.length

                while (col < renderLen && !(isCursorRow && col == cursorCol)) {
                    val c = if (col < line.cells.size) line.cells[col] else null
                    val cFg = c?.fg ?: COLOR_DEFAULT
                    val cBg = c?.bg ?: COLOR_DEFAULT
                    val cFl = c?.flags ?: 0
                    if (cFg != fg0 || cBg != bg0 || cFl != fl0) break
                    out.append(c?.ch ?: ' ')
                    col++
                }

                val endOffset = out.length
                if (endOffset > startOffset) {
                    var resolvedFg = resolveColor(fg0, isDarkTheme)
                    var resolvedBg = resolveColor(bg0, isDarkTheme)
                    if ((fl0 and FLAG_INVERSE) != 0) {
                        val tmp = resolvedFg ?: defaultFg
                        resolvedFg = resolvedBg ?: defaultBg
                        resolvedBg = tmp
                    }
                    if (resolvedFg != null) {
                        out.setSpan(ForegroundColorSpan(resolvedFg), startOffset, endOffset, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (resolvedBg != null) {
                        out.setSpan(BackgroundColorSpan(resolvedBg), startOffset, endOffset, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if ((fl0 and FLAG_BOLD) != 0) {
                        out.setSpan(StyleSpan(Typeface.BOLD), startOffset, endOffset, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if ((fl0 and FLAG_UNDERLINE) != 0) {
                        out.setSpan(UnderlineSpan(), startOffset, endOffset, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }

            if (lineIdx < lastLineIndex) {
                out.append('\n')
            }
        }
        out
    }
}
