package moe.shizuku.manager.deviceinfo

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DeviceInfoActivity : AppBarActivity() {

    private lateinit var heroCard: MaterialCardView
    private lateinit var summaryText: TextView
    private lateinit var btnExport: MaterialButton
    private lateinit var btnExtensions: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var snapshot: DeviceInfoSnapshot? = null
    private var activeTab: InfoTab = InfoTab.OVERVIEW
    private var searchQuery: String = ""
    private val displayed = mutableListOf<DeviceInfoRow>()
    private val adapter = InfoAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.device_info_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_device_info_title)

        heroCard = findViewById(R.id.device_info_hero_card)
        summaryText = findViewById(R.id.device_info_summary)
        btnExport = findViewById(R.id.btn_device_info_export)
        btnExtensions = findViewById(R.id.btn_device_info_extensions)
        btnRefresh = findViewById(R.id.btn_device_info_refresh)
        searchInput = findViewById(R.id.device_info_search)
        tabGroup = findViewById(R.id.device_info_tabs)
        progress = findViewById(R.id.device_info_progress)
        recycler = findViewById(R.id.device_info_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        heroCard.setOnClickListener { showDeviceExtensionsMatrixPopup() }
        btnExtensions.setOnClickListener { showDeviceExtensionsMatrixPopup() }
        btnRefresh.setOnClickListener {
            val snap = snapshot
            val liveInfo = if (snap != null) {
                "Audited metrics: ${snap.rows.size}\nActive tab: ${activeTab.label}\nDevice: ${snap.profile.manufacturer} ${snap.profile.model}"
            } else {
                "Audit in progress…"
            }
            showButtonPopup(
                title = "Refresh Live Hardware & OS Telemetry",
                tag = "ANDROID APIS · SYSFS · PROCFS · DUMPSYS",
                desc = "Re-queries battery current/voltage, USB-PD limits, CPU core frequencies, ARM MIDR microarchitectures, GPU/DMA-BUF allocations, foldable DeviceStateManager posture, thermal zones, KeyMint/StrongBox/DRM, radio interfaces, UFS wear descriptors, sensors, and all running OS processes.",
                liveState = liveInfo,
                actionLabel = "Refresh Now"
            ) { loadSnapshot() }
        }
        btnExport.setOnClickListener { exportReport() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderActiveTab()
            }
        })

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeTab = when (checkedIds.firstOrNull()) {
                R.id.chip_di_soc -> InfoTab.PROCESSOR
                R.id.chip_di_display -> InfoTab.DISPLAY
                R.id.chip_di_kernel -> InfoTab.KERNEL
                R.id.chip_di_security -> InfoTab.SECURITY
                R.id.chip_di_radio -> InfoTab.RADIO
                R.id.chip_di_storage -> InfoTab.STORAGE
                R.id.chip_di_processes -> InfoTab.PROCESSES
                else -> InfoTab.OVERVIEW
            }
            renderActiveTab()
        }

        loadSnapshot()
    }

    private fun loadSnapshot() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val snap = DeviceInfoEngine.collect(applicationContext)
                if (isFinishing || isDestroyed) return@launch
                snapshot = snap
                summaryText.text = "${snap.profile.manufacturer} ${snap.profile.model}\n${snap.profile.shortBadge} · ${snap.rows.size} metrics audited"
                renderActiveTab()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progress.visibility = View.GONE
                }
            }
        }
    }

    private fun renderActiveTab() {
        val snap = snapshot ?: return
        val q = searchQuery.lowercase(Locale.ROOT)
        displayed.clear()
        val base = if (q.isNotEmpty()) {
            val allMatches = snap.rows.filter {
                it.label.lowercase(Locale.ROOT).contains(q) ||
                    it.value.lowercase(Locale.ROOT).contains(q) ||
                    it.category.lowercase(Locale.ROOT).contains(q) ||
                    it.tab.label.lowercase(Locale.ROOT).contains(q)
            }
            summaryText.text = "${snap.profile.manufacturer} ${snap.profile.model}\nShowing ${allMatches.size} matches across all tabs (${snap.rows.size} total)"
            allMatches
        } else {
            summaryText.text = "${snap.profile.manufacturer} ${snap.profile.model}\n${snap.profile.shortBadge} · ${snap.rows.size} metrics audited"
            snap.rows.filter { it.tab == activeTab }
        }
        displayed.addAll(base)
        adapter.notifyDataSetChanged()
    }

    private fun showDeviceExtensionsMatrixPopup() {
        val snap = snapshot ?: return
        val breakdown = buildString {
            appendLine("Device: ${snap.profile.manufacturer} ${snap.profile.model} (${snap.profile.device})")
            appendLine("Profile: ${snap.profile.shortBadge}")
            appendLine("Metrics Audited: ${snap.rows.size} across ${InfoTab.entries.size} subsystems")
            appendLine()
            val highlightKeys = listOf(
                "ISA Security / Vector / Crypto",
                "Vulkan API / Compute",
                "HDR & Wide Color Gamut",
                "DeviceStateManager Posture",
                "Hardware Keystore",
                "KeyMint & Attestation Extensions",
                "Widevine CDM",
                "Bands & Standards",
                "Supported Transports & SE",
                "BT Audio Codecs / LE Audio",
                "Project Mainline / GRF APIs",
                "NAND Wear & Pre-EOL"
            )
            appendLine("Key Hardware & OS Extensions Detected:")
            for (key in highlightKeys) {
                snap.rows.firstOrNull { it.label == key }?.let { r ->
                    appendLine("• [${r.category}] ${r.label}:\n  ${r.value}")
                }
            }
            val cpuMicro = snap.rows.filter { it.category == "CPU Microarch" }
            if (cpuMicro.isNotEmpty()) {
                appendLine()
                appendLine("CPU Core Microarchitecture:")
                cpuMicro.forEach { appendLine("• ${it.label} (${it.value})") }
            }
            val tabCounts = InfoTab.entries.joinToString(" · ") { t ->
                "${t.label}=${snap.rows.count { it.tab == t }}"
            }
            appendLine()
            appendLine("Subsystem Coverage:")
            append(tabCounts)
        }
        showDetailDialog(
            title = "Device Extensions & Hardware Matrix",
            tag = "SHIZUKUXTRA DEEP HARDWARE AUDIT",
            body = breakdown,
            copyValue = breakdown,
            copyValueLabel = "Copy Matrix"
        )
    }

    private fun showRowExtensionPopup(row: DeviceInfoRow) {
        val explanations = explainDeviceExtensions(row)
        val breakdown = buildString {
            appendLine("Metric : ${row.label}")
            appendLine("Value  : ${row.value}")
            appendLine()
            appendLine("Subsystem Context:")
            appendLine(subsystemOverviewFor(row.tab, row.category))
            if (explanations.isNotEmpty()) {
                appendLine()
                appendLine("Extension & Technical Breakdown:")
                explanations.forEach { appendLine("• $it") }
            }
        }
        showDetailDialog(
            title = row.label,
            tag = "${row.tab.label.uppercase(Locale.ROOT)} · ${row.category.uppercase(Locale.ROOT)}",
            body = breakdown,
            copyValue = row.value,
            copyValueLabel = "Copy Value",
            extraCopy = breakdown,
            extraCopyLabel = "Copy Details"
        )
    }

    private fun showButtonPopup(
        title: String,
        tag: String,
        desc: String,
        liveState: String,
        actionLabel: String,
        onAction: () -> Unit
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
        }
        container.addView(TextView(this).apply {
            text = tag
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
        })
        container.addView(TextView(this).apply {
            text = desc
            textSize = 13.5f
            setPadding(0, dp(8), 0, dp(10))
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        })
        container.addView(TextView(this).apply {
            text = liveState
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setBackgroundResource(R.drawable.bg_terminal_tab)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
        })
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(actionLabel) { _, _ -> onAction() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDetailDialog(
        title: String,
        tag: String,
        body: String,
        copyValue: String,
        copyValueLabel: String,
        extraCopy: String? = null,
        extraCopyLabel: String? = null
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
        }
        container.addView(TextView(this).apply {
            text = tag
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
        })
        container.addView(TextView(this).apply {
            text = body
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, dp(4))
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        })

        val b = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(copyValueLabel) { _, _ ->
                copyToClipboard(title, copyValue)
                Toast.makeText(this, "Copied $title", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
        if (extraCopy != null && extraCopyLabel != null) {
            b.setNeutralButton(extraCopyLabel) { _, _ ->
                copyToClipboard("$title Details", extraCopy)
                Toast.makeText(this, "Copied full breakdown", Toast.LENGTH_SHORT).show()
            }
        }
        b.show()
    }

    private fun subsystemOverviewFor(tab: InfoTab, category: String): String = when (tab) {
        InfoTab.OVERVIEW -> "Core Android platform, Mainline/Treble compatibility, battery/USB-PD power delivery, and thermal headroom telemetry for $category."
        InfoTab.PROCESSOR -> "SoC microarchitecture, ARMv8/v9 ISA extensions, GPU/Vulkan compute capabilities, DMA-BUF shared memory, ZRAM compression, and cooling states."
        InfoTab.DISPLAY -> "Display panel geometry, foldable DeviceStateManager hinge/posture state, HDR luminance mastering, Camera2 HAL pipelines, Audio HAL, and hardware video codecs."
        InfoTab.KERNEL -> "Live Linux kernel runtime parameters, sysctl exploit mitigations, clocksources, HW RNG, Netfilter conntrack, loaded modules, block I/O schedulers, and hardware IRQs."
        InfoTab.SECURITY -> "Verified Boot (AVB), KeyMint/StrongBox Hardware Security Module, Widevine/PlayReady DRM, SELinux enforcement, biometrics, and active network attack surface."
        InfoTab.RADIO -> "Cellular baseband & RIL stack, Wi-Fi 6E/7 standards, GNSS receiver hardware, Bluetooth LE Audio/A2DP offload codecs, NFC HCE, UWB, and active IP interfaces."
        InfoTab.STORAGE -> "Mounted storage partitions, UFS NAND SLC/TLC wear & Pre-EOL descriptors, USB bus topology, input drivers, and hardware sensor array specifications."
        InfoTab.PROCESSES -> "Live OS process table including Android apps, isolated sandbox processes, vendor HALs, system daemons, and kernel worker threads."
    }

    private fun explainDeviceExtensions(row: DeviceInfoRow): List<String> {
        val hay = "${row.category} ${row.label} ${row.value}".lowercase(Locale.ROOT)
        val notes = mutableListOf<String>()
        // CPU ISA Extensions
        if ("aes-hw" in hay || " aes " in hay) notes += "AES-HW: Dedicated ARMv8 AES crypto instructions accelerating file-based encryption (FBE) & TLS."
        if ("sha2" in hay) notes += "SHA2: Hardware SHA-256 hashing instructions used by dm-verity, AVB, and TLS certificates."
        if ("sha3" in hay || "sha512" in hay) notes += "SHA3 / SHA512: ARMv8.2+ extended cryptographic digest acceleration."
        if ("dotprod" in hay || "asimddp" in hay) notes += "DotProd: SIMD 8-bit integer dot-product instructions accelerating quantized on-device ML inference."
        if ("bf16" in hay) notes += "BF16: BFloat16 matrix/vector math instructions designed for neural network training and inference."
        if ("i8mm" in hay) notes += "I8MM: Int8 Matrix Multiply acceleration for NNAPI / TensorFlow Lite / LiteRT models."
        if ("sve" in hay) notes += "SVE / SVE2: ARM Scalable Vector Extensions enabling vector-length-agnostic high-throughput SIMD."
        if ("pac" in hay || "paca" in hay) notes += "PAC (Pointer Authentication): Cryptographically signs pointers in unused upper bits to block ROP/JOP exploits."
        if ("bti" in hay) notes += "BTI (Branch Target Identification): Restricts indirect branch landing pads to harden against code-reuse attacks."
        if ("arm-mte" in hay || " mte" in hay) notes += "ARM MTE (Memory Tagging Extension): Hardware lock-and-key tags on 16-byte memory granules catching use-after-free & buffer overflows."
        // Microarchitecture & GPU
        if ("cortex-x" in hay || "oryon" in hay) notes += "Prime/Performance Core: High-IPC out-of-order core handling foreground UI, JS/ART bursts, and single-threaded peaks."
        if ("cortex-a7" in hay) notes += "Performance Cluster: Balanced efficiency/throughput cores driving sustained multitasking and gaming."
        if ("cortex-a5" in hay) notes += "Efficiency Cluster: Low-power cores serving background daemons, idle sync, and always-on tasks."
        if ("vulkan" in hay) notes += "Vulkan API: Low-overhead modern GPU driver supporting compute shaders, explicit sync, and dEQP conformance."
        if ("dmabuf" in hay || "dma-buf" in hay) notes += "DMA-BUF: Zero-copy kernel buffer sharing across GPU, SurfaceFlinger HWC, Camera ISP, and MediaCodecs."
        if ("zram" in hay) notes += "ZRAM: Compressed RAM swap block device increasing effective memory capacity without wearing flash storage."
        // Display, Foldable, Camera, Audio
        if ("dolby vision" in hay || "hdr10" in hay || "hlg" in hay) notes += "HDR & Luminance: High Dynamic Range tone-mapping supporting wide 10-bit+ color and high peak nit brightness."
        if ("wcg=true" in hay) notes += "WCG (Wide Color Gamut): Display supports Display-P3 / DCI-P3 color spaces beyond standard sRGB."
        if ("hinge" in hay || "device_state" in hay || "foldable" in hay) notes += "Foldable Posture: DeviceStateManager & hinge angle sensor dynamically transition apps between cover and unfolded displays."
        if ("level_3" in hay) notes += "Camera2 LEVEL_3: Highest Android Camera HAL tier supporting YUV reprocessing, RAW DNG capture, and multi-stream output."
        if ("ois=true" in hay) notes += "OIS: Optical Image Stabilization physically shifts lens/sensor elements to counter hand shake."
        if ("raw=true" in hay) notes += "RAW DNG: Sensor exposes uncompressed 10/12/14-bit Bayer sensor data for computational photography."
        if ("spatial=true" in hay) notes += "Android Spatializer: Hardware/DSP binaural head-tracked 3D surround audio rendering."
        // Security & DRM
        if ("strongbox=true" in hay) notes += "StrongBox HSM: Dedicated tamper-resistant discrete Secure Element (e.g., Titan M2 / Knox Vault) storing hardware-backed keys."
        if ("appattestkey=true" in hay) notes += "KeyMint App Attest Key: Hardware-rooted cryptographic attestation proving app & boot state integrity."
        if ("widevine" in hay && "l1" in hay) notes += "Widevine L1: Highest DRM tier performing cryptographic decryption & video decode entirely inside the TEE (Trusted Execution Environment)."
        if ("hdcp" in hay) notes += "HDCP: High-bandwidth Digital Content Protection encrypting external display video outputs."
        if ("enforcing" in hay) notes += "SELinux Enforcing: Kernel Mandatory Access Control actively blocks unauthorized domain operations."
        if ("verified boot" in hay || "vbmeta" in hay) notes += "AVB / VBMeta: Cryptographic boot-chain verification from ROM bootloader through kernel, system, and vendor partitions."
        // Radio & Connectivity
        if ("wi-fi 7" in hay || "11be" in hay) notes += "Wi-Fi 7 (802.11be): Supports 320 MHz channels, 4K-QAM, and Multi-Link Operation (MLO) across 2.4/5/6 GHz."
        if ("wi-fi 6" in hay || "11ax" in hay) notes += "Wi-Fi 6/6E (802.11ax): OFDMA & 6 GHz spectrum support for lower congestion and higher efficiency."
        if ("uwb" in hay) notes += "UWB (Ultra-Wideband): Centimeter-accurate time-of-flight spatial ranging for Digital Car Keys & Nearby Share."
        if ("nfc-hce" in hay || "ese" in hay) notes += "NFC HCE / eSE: Contactless payment & transit card emulation via host software or embedded Secure Element."
        if ("le_audio" in hay || "a2dp_offload" in hay) notes += "BT Audio Offload / LE Audio: DSP-offloaded high-bitrate codecs (LDAC/aptX/LHDC) & low-power LC3/Auracast streaming."
        // Platform & Storage
        if ("16384" in hay) notes += "16KB Page Size: Native 16KB virtual memory pages reducing TLB misses and speeding app startup on modern kernels."
        if ("mainline" in hay || "apex" in hay) notes += "Project Mainline (APEX): Modular Android OS components updatable independently via Google Play System Updates."
        if ("slc=" in hay || "pre-eol" in hay) notes += "UFS Health Descriptor: Hardware NAND controller telemetry reporting flash wear buckets (0-10%..90-100%) and spare block reserves."
        if ("usb-pd" in hay || "negotiated supply" in hay) notes += "USB Power Delivery: Dynamic voltage/current contract negotiated between charger and PMIC."
        if ("thermal headroom" in hay) notes += "Thermal Headroom: Android PowerManager forecast (0.0..1.0+) predicting remaining thermal budget before throttling."
        if ("clocksource" in hay || "hwrng" in hay || "conntrack" in hay) notes += "Kernel Runtime Internals: Hardware monotonic timers, True RNG entropy source, and Netfilter connection tracking."
        return notes.take(8)
    }

    private fun exportReport() {
        val snap = snapshot ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Export Device Profile")
            .setItems(arrayOf("Share / Copy Full Text Report (.txt)", "Share / Copy Structured JSON (.json)")) { _, which ->
                val isJson = which == 1
                val payload = if (isJson) snap.toFullReportJson() else snap.toFullReportText()
                val ext = if (isJson) "json" else "txt"
                val mime = if (isJson) "application/json" else "text/plain"
                copyToClipboard("Device Info Report", payload)

                runCatching {
                    val dir = File(cacheDir, "device_reports").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val file = File(dir, "shizuku_device_info_$stamp.$ext")
                    file.writeText(payload)
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Share Device Report"))
                }.onFailure {
                    Toast.makeText(this, "Copied full $ext report to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class InfoAdapter : RecyclerView.Adapter<InfoAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val category: TextView,
            val label: TextView,
            val value: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                isClickable = true
                isFocusable = true
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val category = TextView(parent.context).apply {
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            }
            val label = TextView(parent.context).apply {
                textSize = 13.5f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, Typeface.BOLD)
            }
            val value = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            col.addView(category)
            col.addView(label)
            col.addView(value)
            card.addView(col)
            return VH(card, category, label, value)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = displayed[position]
            holder.category.text = "${row.tab.label.uppercase(Locale.ROOT)} · ${row.category.uppercase(Locale.ROOT)}"
            holder.label.text = row.label
            holder.value.text = row.value
            holder.card.setOnClickListener {
                if (row.inspectPid > 0) {
                    lifecycleScope.launch {
                        val procDetail = DeviceInfoEngine.inspectPid(row.inspectPid)
                        if (isFinishing || isDestroyed) return@launch
                        val body = "Summary:\n${row.value}\n\n/proc/${row.inspectPid} Live Audit:\n$procDetail"
                        runCatching {
                            showDetailDialog(
                                title = row.label,
                                tag = "LIVE PROCESS AUDIT · ${row.category.uppercase(Locale.ROOT)}",
                                body = body,
                                copyValue = procDetail,
                                copyValueLabel = "Copy Process Audit"
                            )
                        }
                    }
                } else {
                    showRowExtensionPopup(row)
                }
            }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
