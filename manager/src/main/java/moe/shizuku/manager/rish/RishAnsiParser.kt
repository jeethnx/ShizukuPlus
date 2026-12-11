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
 * Adaptive ANSI SGR escape parser supporting both Light and Dark/Black Material themes.
 */
object RishAnsiParser {

    private val CSI_REGEX = Regex("\u001B\\[([0-9;?]*)([A-Za-z])")
    private val OSC_REGEX = Regex("\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)")
    private val OTHER_ESC_REGEX = Regex("\u001B[()0-9A-Za-z=><]")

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

    fun parse(raw: String, isDarkTheme: Boolean): SpannableStringBuilder {
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace(OSC_REGEX, "")
            .replace(Regex("\r(?!\n)"), "\n")
            .replace("\u0007", "")

        val stdColors = if (isDarkTheme) DARK_STANDARD else LIGHT_STANDARD
        val brightColors = if (isDarkTheme) DARK_BRIGHT else LIGHT_BRIGHT

        val out = SpannableStringBuilder()
        var fg: Int? = null
        var bg: Int? = null
        var bold = false
        var underline = false

        var lastIndex = 0
        for (match in CSI_REGEX.findAll(cleaned)) {
            if (match.range.first > lastIndex) {
                val segment = cleaned.substring(lastIndex, match.range.first)
                    .replace(OTHER_ESC_REGEX, "")
                appendStyled(out, segment, fg, bg, bold, underline)
            }
            val cmd = match.groupValues[2]
            if (cmd == "m") {
                val paramsStr = match.groupValues[1]
                val params = if (paramsStr.isEmpty()) listOf(0) else paramsStr.split(";").mapNotNull { it.toIntOrNull() }
                var i = 0
                while (i < params.size) {
                    when (val p = params[i]) {
                        0 -> {
                            fg = null; bg = null; bold = false; underline = false
                        }
                        1 -> bold = true
                        4 -> underline = true
                        22 -> bold = false
                        24 -> underline = false
                        in 30..37 -> fg = stdColors[p - 30]
                        39 -> fg = null
                        in 40..47 -> bg = stdColors[p - 40]
                        49 -> bg = null
                        in 90..97 -> fg = brightColors[p - 90]
                        in 100..107 -> bg = brightColors[p - 100]
                        38 -> {
                            val parsed = parseExtendedColor(params, i + 1, stdColors, brightColors)
                            if (parsed != null) {
                                fg = parsed.first
                                i = parsed.second - 1
                            }
                        }
                        48 -> {
                            val parsed = parseExtendedColor(params, i + 1, stdColors, brightColors)
                            if (parsed != null) {
                                bg = parsed.first
                                i = parsed.second - 1
                            }
                        }
                    }
                    i++
                }
            }
            lastIndex = match.range.last + 1
        }

        if (lastIndex < cleaned.length) {
            val tail = cleaned.substring(lastIndex).replace(OTHER_ESC_REGEX, "")
            appendStyled(out, tail, fg, bg, bold, underline)
        }

        return out
    }

    private fun parseExtendedColor(
        params: List<Int>,
        start: Int,
        std: IntArray,
        bright: IntArray
    ): Pair<Int, Int>? {
        if (start >= params.size) return null
        return when (params[start]) {
            5 -> {
                if (start + 1 >= params.size) null
                else xterm256ToColor(params[start + 1], std, bright) to (start + 2)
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

    private fun xterm256ToColor(code: Int, std: IntArray, bright: IntArray): Int {
        return when {
            code in 0..7 -> std[code]
            code in 8..15 -> bright[code - 8]
            code in 16..231 -> {
                val c = code - 16
                val r = (c / 36) * 51
                val g = ((c / 6) % 6) * 51
                val b = (c % 6) * 51
                Color.rgb(r, g, b)
            }
            code in 232..255 -> {
                val v = 8 + (code - 232) * 10
                Color.rgb(v, v, v)
            }
            else -> std[7]
        }
    }

    private fun appendStyled(
        sb: SpannableStringBuilder,
        text: String,
        fg: Int?,
        bg: Int?,
        bold: Boolean,
        underline: Boolean
    ) {
        if (text.isEmpty()) return
        val start = sb.length
        sb.append(text)
        val end = sb.length
        if (fg != null) {
            sb.setSpan(ForegroundColorSpan(fg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (bg != null) {
            sb.setSpan(BackgroundColorSpan(bg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (bold) {
            sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (underline) {
            sb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
