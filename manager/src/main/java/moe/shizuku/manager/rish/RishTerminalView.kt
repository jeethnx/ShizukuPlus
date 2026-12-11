package moe.shizuku.manager.rish

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.widget.AppCompatTextView

/**
 * Interactive full-featured terminal view with direct IME & hardware keyboard input.
 * Uses InputType.TYPE_NULL + custom BaseInputConnection
 * so Samsung Keyboard, Gboard, and physical keyboards send keystrokes & Enter straight into the PTY
 * with the blinking cursor rendered directly inside the terminal.
 */
class RishTerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    interface TerminalInputListener {
        fun onTextCommitted(text: String)
        fun onKeyPressed(keyCode: Int, event: KeyEvent): Boolean
        fun onTerminalSizeChanged(cols: Int, rows: Int)
    }

    var inputListener: TerminalInputListener? = null

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private var lastCols = 0
    private var lastRows = 0

    init {
        typeface = Typeface.MONOSPACE
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Disable IME autocomplete/autocorrect buffering so Enter, Backspace,
        // and every character go straight to the live PTY.
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE

        return object : BaseInputConnection(this, false) {
            private var lastComposing = ""

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val str = text?.toString().orEmpty()
                if (lastComposing.isNotEmpty()) {
                    // Replace previously streamed composing characters before committing final text
                    if (str.startsWith(lastComposing)) {
                        val delta = str.substring(lastComposing.length)
                        if (delta.isNotEmpty()) inputListener?.onTextCommitted(delta)
                    } else {
                        repeat(lastComposing.length) {
                            inputListener?.onTextCommitted("\u007F")
                        }
                        if (str.isNotEmpty()) inputListener?.onTextCommitted(str)
                    }
                    lastComposing = ""
                } else if (str.isNotEmpty()) {
                    inputListener?.onTextCommitted(str)
                }
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val str = text?.toString().orEmpty()
                if (str.startsWith(lastComposing)) {
                    val delta = str.substring(lastComposing.length)
                    if (delta.isNotEmpty()) inputListener?.onTextCommitted(delta)
                } else {
                    if (lastComposing.isNotEmpty()) {
                        repeat(lastComposing.length) {
                            inputListener?.onTextCommitted("\u007F")
                        }
                    }
                    if (str.isNotEmpty()) inputListener?.onTextCommitted(str)
                }
                lastComposing = str
                return true
            }

            override fun finishComposingText(): Boolean {
                lastComposing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength == 0 && afterLength == 0) {
                    inputListener?.onTextCommitted("\u007F")
                    return true
                }
                if (lastComposing.isNotEmpty()) {
                    val del = beforeLength.coerceAtMost(lastComposing.length)
                    lastComposing = lastComposing.dropLast(del)
                }
                repeat(beforeLength.coerceAtLeast(0)) {
                    inputListener?.onTextCommitted("\u007F")
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                        lastComposing = ""
                    } else if (event.keyCode == KeyEvent.KEYCODE_DEL && lastComposing.isNotEmpty()) {
                        lastComposing = lastComposing.dropLast(1)
                    }
                    if (inputListener?.onKeyPressed(event.keyCode, event) == true) {
                        return true
                    }
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (inputListener?.onKeyPressed(keyCode, event) == true) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchMoved = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(event.x - touchDownX) > 20f || kotlin.math.abs(event.y - touchDownY) > 20f) {
                    touchMoved = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!touchMoved) {
                    focusAndShowKeyboard()
                }
            }
        }
        return super.onTouchEvent(event)
    }

    fun focusAndShowKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun reportTerminalSize(viewportHeightPx: Int) {
        val availWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val availHeight = (viewportHeightPx - paddingTop - paddingBottom).coerceAtLeast(1)
        val charWidth = paint.measureText("M").coerceAtLeast(1f)
        val lineHeightPx = lineHeight.coerceAtLeast(1)
        val cols = (availWidth / charWidth).toInt().coerceIn(24, 240)
        val rows = (availHeight / lineHeightPx).toInt().coerceIn(6, 120)
        if (cols != lastCols || rows != lastRows) {
            lastCols = cols
            lastRows = rows
            inputListener?.onTerminalSizeChanged(cols, rows)
        }
    }
}
