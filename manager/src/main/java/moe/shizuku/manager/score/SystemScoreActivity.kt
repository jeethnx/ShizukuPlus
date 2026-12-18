package moe.shizuku.manager.score

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SystemScoreActivity : AppBarActivity() {

    private lateinit var heroValue: TextView
    private lateinit var heroHeadline: TextView
    private lateinit var heroGrade: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroProgress: LinearProgressIndicator
    private lateinit var btnRescan: MaterialButton
    private lateinit var btnCopyMd: MaterialButton
    private lateinit var btnCopyJson: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var domainsContainer: LinearLayout
    private lateinit var recsHeader: TextView
    private lateinit var recsContainer: LinearLayout

    private var lastReport: SystemScoreEngine.SystemScoreReport? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.system_score_activity)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_system_score_title)
        supportActionBar?.subtitle = "One-Tap Security Posture & Sanitized Report"

        heroValue = findViewById(R.id.score_hero_value)
        heroHeadline = findViewById(R.id.score_hero_headline)
        heroGrade = findViewById(R.id.score_hero_grade)
        heroMeta = findViewById(R.id.score_hero_meta)
        heroProgress = findViewById(R.id.score_progress_bar)
        btnRescan = findViewById(R.id.btn_score_rescan)
        btnCopyMd = findViewById(R.id.btn_score_copy_md)
        btnCopyJson = findViewById(R.id.btn_score_copy_json)
        btnShare = findViewById(R.id.btn_score_share)
        domainsContainer = findViewById(R.id.score_domains_container)
        recsHeader = findViewById(R.id.score_recs_header)
        recsContainer = findViewById(R.id.score_recs_container)

        btnRescan.setOnClickListener { runScan() }
        btnCopyMd.setOnClickListener {
            val report = lastReport ?: return@setOnClickListener
            copyText("Shizuku Xtra System Posture Report", report.markdownReport)
            Toast.makeText(this, "Sanitized Markdown report copied (${report.overallScore}/100)", Toast.LENGTH_SHORT).show()
        }
        btnCopyJson.setOnClickListener {
            val report = lastReport ?: return@setOnClickListener
            copyText("Shizuku Xtra System Posture JSON", report.jsonReport)
            Toast.makeText(this, "Sanitized JSON report copied", Toast.LENGTH_SHORT).show()
        }
        btnShare.setOnClickListener {
            val report = lastReport ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Shizuku Xtra System Posture Report (${report.overallScore}/100 · Grade ${report.grade})")
                putExtra(Intent.EXTRA_TEXT, report.markdownReport)
            }
            startActivity(Intent.createChooser(shareIntent, "Share Sanitized System Report"))
        }

        runScan()
    }

    private fun setLoading(loading: Boolean) {
        btnRescan.isEnabled = !loading
        btnCopyMd.isEnabled = !loading && lastReport != null
        btnCopyJson.isEnabled = !loading && lastReport != null
        btnShare.isEnabled = !loading && lastReport != null
        heroProgress.isIndeterminate = loading
    }

    private fun runScan() {
        lifecycleScope.launch {
            setLoading(true)
            val report = SystemScoreEngine.evaluateFullSystem(applicationContext)
            lastReport = report
            renderReport(report)
            setLoading(false)
        }
    }

    private fun renderReport(report: SystemScoreEngine.SystemScoreReport) {
        val okColor = ThemeColors.success(this)
        val warnColor = ThemeColors.warning(this)
        val errColor = ThemeColors.danger(this)

        val gradeColor = when {
            report.overallScore >= 85 -> okColor
            report.overallScore >= 65 -> warnColor
            else -> errColor
        }

        heroValue.text = "${report.overallScore} / 100"
        heroHeadline.text = report.headline
        heroGrade.text = report.grade
        heroGrade.setTextColor(gradeColor)
        heroGrade.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(gradeColor, 0x24))
            setStroke((1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1), gradeColor)
        }

        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(report.timestampMs))
        heroMeta.text = "${report.deviceSummary} · Audited $ts · Sanitized (zero personal IDs)"

        heroProgress.isIndeterminate = false
        heroProgress.setProgressCompat(report.overallScore, true)
        heroProgress.setIndicatorColor(gradeColor)

        domainsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (domain in report.domains) {
            val row = inflater.inflate(R.layout.item_score_domain, domainsContainer, false)
            row.findViewById<TextView>(R.id.domain_title).text = "${domain.title} (${domain.weightPct}%)"

            val badge = row.findViewById<TextView>(R.id.domain_badge)
            badge.text = "${domain.score}/100 · ${domain.statusLabel}"
            val color = when {
                domain.score >= 85 -> okColor
                domain.score >= 60 -> warnColor
                else -> errColor
            }
            badge.setTextColor(color)

            val bar = row.findViewById<LinearProgressIndicator>(R.id.domain_progress)
            bar.setProgressCompat(domain.score, true)
            bar.setIndicatorColor(color)

            row.findViewById<TextView>(R.id.domain_detail).text = domain.detail

            val actionBtn = row.findViewById<MaterialButton>(R.id.domain_action_btn)
            actionBtn.text = domain.actionLabel
            actionBtn.setOnClickListener {
                startActivity(Intent(this, domain.activityClass))
            }

            domainsContainer.addView(row)
        }

        recsContainer.removeAllViews()
        if (report.recommendations.isEmpty()) {
            recsHeader.visibility = View.GONE
        } else {
            recsHeader.visibility = View.VISIBLE
            for (rec in report.recommendations) {
                val row = inflater.inflate(R.layout.item_score_domain, recsContainer, false)
                row.findViewById<TextView>(R.id.domain_title).text = rec.title
                val badge = row.findViewById<TextView>(R.id.domain_badge)
                badge.text = rec.potentialGain
                badge.setTextColor(warnColor)
                row.findViewById<LinearProgressIndicator>(R.id.domain_progress).visibility = View.GONE
                row.findViewById<TextView>(R.id.domain_detail).text = rec.reason
                val actionBtn = row.findViewById<MaterialButton>(R.id.domain_action_btn)
                actionBtn.text = "Fix"
                actionBtn.setOnClickListener {
                    startActivity(Intent(this, rec.activityClass))
                }
                recsContainer.addView(row)
            }
        }
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
