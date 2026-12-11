package moe.shizuku.manager.sensors

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.ShizukuShell

enum class SensorLabCategory {
    SENSORS,
    WAKEUPS,
    THERMALS,
    POWER
}

data class SensorLabItem(
    val category: SensorLabCategory,
    val title: String,
    val badge: String,
    val detail: String,
    val highlightLevel: Int = 0 // 0=normal, 1=warn, 2=hot/high
)

data class SensorLabSnapshot(
    val headline: String,
    val subline: String,
    val items: List<SensorLabItem>
)

object SensorLabEngine {

    suspend fun collectSnapshot(): SensorLabSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext SensorLabSnapshot(
                headline = "Shizuku Offline",
                subline = "Start Shizuku to read live Sensor HAL, Wakeup Alarms, Thermal Zones & USB-PD telemetry.",
                items = emptyList()
            )
        }

        val cmd = """
            echo "===POWER==="
            dumpsys battery 2>/dev/null
            echo "CURR_NOW=${'$'}(cat /sys/class/power_supply/battery/current_now 2>/dev/null || echo N/A)"
            echo "VOLT_NOW=${'$'}(cat /sys/class/power_supply/battery/voltage_now 2>/dev/null || echo N/A)"
            echo "===THERMAL==="
            cmd thermalservice status 2>/dev/null
            dumpsys thermalservice 2>/dev/null | grep -E "mValue=|Temperature\{" | head -n 24
            echo "===SENSORS==="
            dumpsys sensorservice 2>/dev/null | grep -E "Active sensors|Connection|mA|Hz|0x" | head -n 36
            echo "===WAKEUPS==="
            dumpsys alarm 2>/dev/null | grep -E "wakeups:|u0a[0-9]+" | head -n 32
        """.trimIndent()

        val raw = ShizukuShell.exec(cmd, timeoutMs = 15_000L).stdout
        val items = mutableListOf<SensorLabItem>()

        var section = ""
        var batteryLevel = "--"
        var batteryTempC = "--"
        var voltageMv = 0L
        var currentUa = 0L
        var thermalStatus = "NONE"

        raw.lineSequence().forEach { lineRaw ->
            val line = lineRaw.trim()
            if (line.startsWith("===")) {
                section = line.replace("=", "").trim()
                return@forEach
            }
            if (line.isBlank()) return@forEach

            when (section) {
                "POWER" -> {
                    when {
                        line.startsWith("level:") -> batteryLevel = line.substringAfter(':').trim()
                        line.startsWith("temperature:") -> {
                            val tenths = line.substringAfter(':').trim().toIntOrNull()
                            if (tenths != null) batteryTempC = String.format("%.1f°C", tenths / 10.0)
                        }
                        line.startsWith("voltage:") -> {
                            val v = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                            if (v > 0L) voltageMv = if (v > 10000L) v / 1000L else v
                        }
                        line.startsWith("CURR_NOW=") -> {
                            val c = line.substringAfter('=').trim().toLongOrNull()
                            if (c != null) currentUa = c
                        }
                        line.startsWith("VOLT_NOW=") -> {
                            val v = line.substringAfter('=').trim().toLongOrNull()
                            if (v != null && v > 0L) voltageMv = if (v > 100_000L) v / 1000L else v
                        }
                        line.startsWith("status:") || line.startsWith("Max charging") || line.startsWith("AC powered") || line.startsWith("USB powered") || line.startsWith("Wireless powered") -> {
                            items.add(
                                SensorLabItem(
                                    category = SensorLabCategory.POWER,
                                    title = line.substringBefore(':').trim(),
                                    badge = line.substringAfter(':').trim(),
                                    detail = "Live BatteryService / USB-PD rail readout"
                                )
                            )
                        }
                    }
                }
                "THERMAL" -> {
                    if (!line.contains("Temperature{") && !line.contains("mValue=")) {
                        thermalStatus = line.take(36)
                    } else {
                        val name = Regex("mName=([^,}]+)").find(line)?.groupValues?.get(1) ?: "Thermal Sensor"
                        val value = Regex("mValue=([^,}]+)").find(line)?.groupValues?.get(1)?.toFloatOrNull()
                        val type = Regex("mType=([^,}]+)").find(line)?.groupValues?.get(1).orEmpty()
                        if (value != null && value > -50f && value < 140f) {
                            val lvl = when {
                                value >= 48f -> 2
                                value >= 40f -> 1
                                else -> 0
                            }
                            items.add(
                                SensorLabItem(
                                    category = SensorLabCategory.THERMALS,
                                    title = name,
                                    badge = String.format("%.1f°C", value),
                                    detail = "Type=$type · Thermal HAL sensor reading",
                                    highlightLevel = lvl
                                )
                            )
                        }
                    }
                }
                "SENSORS" -> {
                    val ma = Regex("([0-9.]+)\\s*mA").find(line)?.groupValues?.get(1)
                    val hz = Regex("([0-9.]+)\\s*Hz").find(line)?.groupValues?.get(1)
                    val name = line.substringBefore('|').substringBefore('(').trim().take(48)
                    if (name.length > 3) {
                        items.add(
                            SensorLabItem(
                                category = SensorLabCategory.SENSORS,
                                title = name,
                                badge = when {
                                    hz != null -> "${hz}Hz"
                                    ma != null -> "${ma}mA"
                                    line.contains("Active", true) -> "ACTIVE"
                                    else -> "HAL"
                                },
                                detail = line.take(220)
                            )
                        )
                    }
                }
                "WAKEUPS" -> {
                    val wakeups = Regex("(\\d+)\\s+wakeups").find(line)?.groupValues?.get(1)?.toIntOrNull()
                    if (wakeups != null && wakeups > 0) {
                        val pkg = Regex("(u0a\\d+:[^\\s]+|[a-zA-Z0-9_]+\\.[a-zA-Z0-9_.]+)").find(line)?.value ?: line.take(40)
                        items.add(
                            SensorLabItem(
                                category = SensorLabCategory.WAKEUPS,
                                title = pkg.substringAfter(':'),
                                badge = "$wakeups wakeups",
                                detail = line.take(200),
                                highlightLevel = if (wakeups >= 50) 2 else if (wakeups >= 15) 1 else 0
                            )
                        )
                    }
                }
            }
        }

        // Compute live power rail summary
        val volts = voltageMv / 1000.0
        val currentMa = if (kotlin.math.abs(currentUa) > 10_000L) currentUa / 1000.0 else currentUa.toDouble()
        val watts = kotlin.math.abs(volts * currentMa / 1000.0)
        if (voltageMv > 0L) {
            items.add(
                0,
                SensorLabItem(
                    category = SensorLabCategory.POWER,
                    title = "Live Rail Power Telemetry",
                    badge = String.format("%.2f W", watts),
                    detail = String.format("Voltage: %.3f V (%d mV) · Current: %.0f mA · Battery: %s%% (%s)", volts, voltageMv, currentMa, batteryLevel, batteryTempC),
                    highlightLevel = if (watts > 20.0) 1 else 0
                )
            )
        }

        val headline = "Battery $batteryLevel% · $batteryTempC · Thermal: $thermalStatus"
        val subline = String.format(
            "Rail: %.2fV / %.0fmA (%.2fW) · %d Sensors · %d Wakeup Sources · %d Thermal Zones",
            volts,
            currentMa,
            watts,
            items.count { it.category == SensorLabCategory.SENSORS },
            items.count { it.category == SensorLabCategory.WAKEUPS },
            items.count { it.category == SensorLabCategory.THERMALS }
        )

        SensorLabSnapshot(headline, subline, items)
    }

    suspend fun resetThermalOverride(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline."
        val res = ShizukuShell.exec("cmd thermalservice reset 2>&1", timeoutMs = 8_000L)
        res.isSuccess to (res.stdout.ifBlank { "Thermal HAL overrides reset to system default." })
    }

    suspend fun setSensorPrivacy(enabled: Boolean): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline."
        val action = if (enabled) "enable" else "disable"
        val mic = ShizukuShell.exec("cmd sensor_privacy $action 0 microphone 2>&1", timeoutMs = 8_000L)
        val cam = ShizukuShell.exec("cmd sensor_privacy $action 0 camera 2>&1", timeoutMs = 8_000L)
        val ok = mic.isSuccess || cam.isSuccess
        ok to when {
            !ok -> "SensorPrivacy failed: ${(mic.combined.ifBlank { cam.combined }).take(90)}"
            enabled -> "Global Mic & Camera sensor kill-switch ENABLED"
            else -> "Global Mic & Camera sensors RESTORED"
        }
    }
}
