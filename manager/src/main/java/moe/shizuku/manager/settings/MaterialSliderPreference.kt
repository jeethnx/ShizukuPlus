package moe.shizuku.manager.settings

import android.content.Context
import android.util.AttributeSet
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.slider.Slider
import moe.shizuku.manager.R
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Material 3 Slider Preference supporting both integer and float values,
 * optional SharedPreferences String compatibility (for existing String-stored settings),
 * live readout badge, and deferred commit on touch release so Shizuku shell commands
 * only execute once per drag gesture.
 */
class MaterialSliderPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle
) : Preference(context, attrs, defStyleAttr) {

    var valueFrom: Float = 0f
    var valueTo: Float = 100f
    var stepSize: Float = 1f
    var defaultSliderValue: Float = 0f
    var unit: String = ""
    var isFloat: Boolean = false
    var storeAsString: Boolean = true
    var decimals: Int = 2

    private var currentValue: Float = 0f
    private var valueSet = false
    private var commitListener: ((Float) -> Boolean)? = null

    init {
        layoutResource = R.layout.preference_material_slider
        if (attrs != null) {
            val a = context.obtainStyledAttributes(attrs, R.styleable.MaterialSliderPreference)
            valueFrom = a.getFloat(R.styleable.MaterialSliderPreference_sliderValueFrom, 0f)
            valueTo = a.getFloat(R.styleable.MaterialSliderPreference_sliderValueTo, 100f)
            stepSize = a.getFloat(R.styleable.MaterialSliderPreference_sliderStepSize, 1f)
            defaultSliderValue = a.getFloat(R.styleable.MaterialSliderPreference_sliderDefaultValue, valueFrom)
            unit = a.getString(R.styleable.MaterialSliderPreference_sliderUnit).orEmpty()
            isFloat = a.getBoolean(R.styleable.MaterialSliderPreference_sliderIsFloat, false)
            storeAsString = a.getBoolean(R.styleable.MaterialSliderPreference_sliderStoreAsString, true)
            decimals = a.getInt(R.styleable.MaterialSliderPreference_sliderDecimals, 2)
            a.recycle()
        }
        currentValue = snapAndClamp(defaultSliderValue)
    }

    fun setOnSliderCommitListener(listener: ((Float) -> Boolean)?) {
        commitListener = listener
    }

    fun setSliderValue(newVal: Float, persist: Boolean = false) {
        val snapped = snapAndClamp(newVal)
        val changed = !valueSet || currentValue != snapped
        currentValue = snapped
        valueSet = true
        if (persist && shouldPersist()) {
            persistSliderValue(snapped)
        }
        if (changed) {
            notifyChanged()
        }
    }

    fun getSliderValue(): Float = currentValue

    override fun onSetInitialValue(defaultValue: Any?) {
        val def = when (defaultValue) {
            is Number -> defaultValue.toFloat()
            is String -> defaultValue.toFloatOrNull() ?: defaultSliderValue
            else -> defaultSliderValue
        }
        currentValue = snapAndClamp(readPersistedValue(def))
        valueSet = true
    }

    private fun readPersistedValue(fallback: Float): Float {
        if (!shouldPersist()) return fallback
        val sp = sharedPreferences ?: return fallback
        return try {
            if (storeAsString) {
                sp.getString(key, null)?.toFloatOrNull() ?: fallback
            } else if (isFloat) {
                if (sp.contains(key)) sp.getFloat(key, fallback) else fallback
            } else {
                if (sp.contains(key)) sp.getInt(key, fallback.roundToInt()).toFloat() else fallback
            }
        } catch (_: ClassCastException) {
            try {
                if (isFloat) sp.getFloat(key, fallback)
                else sp.getInt(key, fallback.roundToInt()).toFloat()
            } catch (_: Throwable) {
                fallback
            }
        }
    }

    private fun persistSliderValue(value: Float) {
        if (!shouldPersist()) return
        val editor = sharedPreferences?.edit() ?: return
        if (storeAsString) {
            val formatted = if (isFloat) formatNumber(value) else value.roundToInt().toString()
            editor.putString(key, formatted)
        } else if (isFloat) {
            editor.putFloat(key, value)
        } else {
            editor.putInt(key, value.roundToInt())
        }
        editor.apply()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.itemView.isClickable = false
        val valueText = holder.findViewById(R.id.slider_value_text) as? TextView
        val slider = holder.findViewById(R.id.preference_slider) as? Slider ?: return

        slider.clearOnChangeListeners()
        slider.clearOnSliderTouchListeners()

        val safeFrom = valueFrom
        val safeTo = if (valueTo > valueFrom) valueTo else valueFrom + 1f
        val safeStep = if (stepSize > 0f) stepSize else 1f
        val clamped = snapAndClamp(currentValue)

        slider.valueFrom = safeFrom
        slider.valueTo = safeTo
        slider.stepSize = safeStep
        slider.value = clamped
        slider.isEnabled = isEnabled
        valueText?.text = formatDisplay(clamped)

        slider.setLabelFormatter { v -> formatDisplay(snapAndClamp(v)) }

        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                valueText?.text = formatDisplay(snapAndClamp(value))
            }
        }

        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) = Unit
            override fun onStopTrackingTouch(s: Slider) {
                val snapped = snapAndClamp(s.value)
                valueText?.text = formatDisplay(snapped)
                val shouldApply = commitListener?.invoke(snapped) ?: callChangeListener(
                    if (storeAsString) {
                        if (isFloat) formatNumber(snapped) else snapped.roundToInt().toString()
                    } else if (isFloat) {
                        snapped
                    } else {
                        snapped.roundToInt()
                    }
                )
                if (shouldApply) {
                    currentValue = snapped
                    valueSet = true
                    persistSliderValue(snapped)
                } else {
                    s.value = currentValue
                    valueText?.text = formatDisplay(currentValue)
                }
            }
        })
    }

    private fun snapAndClamp(raw: Float): Float {
        val c = raw.coerceIn(valueFrom, valueTo)
        if (stepSize <= 0f) return c
        val steps = ((c - valueFrom) / stepSize).roundToInt()
        return (valueFrom + steps * stepSize).coerceIn(valueFrom, valueTo)
    }

    private fun formatNumber(value: Float): String {
        return if (isFloat) {
            val raw = String.format(Locale.US, "%.${decimals}f", value)
            if (decimals >= 2 && raw.endsWith("0") && !raw.endsWith(".0")) raw.dropLast(1) else raw
        } else {
            value.roundToInt().toString()
        }
    }

    private fun formatDisplay(value: Float): String {
        val num = formatNumber(value)
        return if (unit.isNotEmpty()) "$num$unit" else num
    }
}
