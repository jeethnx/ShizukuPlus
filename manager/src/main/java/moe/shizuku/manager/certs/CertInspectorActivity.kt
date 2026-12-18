package moe.shizuku.manager.certs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class CertInspectorActivity : AppBarActivity() {

    private sealed class ListRow {
        data class SystemCert(val item: CertAuditItem) : ListRow()
        data class CreatedCert(val bundle: CreatedCertBundle) : ListRow()
    }

    // Mode tabs
    private lateinit var modeTabs: ChipGroup
    private lateinit var tabAudit: Chip
    private lateinit var tabSuite: Chip
    private lateinit var auditContainer: View
    private lateinit var suiteContainer: ScrollView
    private lateinit var progress: LinearProgressIndicator

    // Audit tab views
    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var chipCreated: Chip
    private lateinit var recycler: RecyclerView

    // Creator Suite views
    private lateinit var suitePresetSpinner: Spinner
    private lateinit var suitePresetDesc: TextView
    private lateinit var suiteIssuerSpinner: Spinner
    private lateinit var suiteJcaSummary: TextView
    private lateinit var suiteCn: EditText
    private lateinit var suiteOrg: EditText
    private lateinit var suiteOu: EditText
    private lateinit var suiteCountry: EditText
    private lateinit var suiteLocality: EditText
    private lateinit var suiteState: EditText
    private lateinit var suiteEmail: EditText
    private lateinit var suiteSan: EditText
    private lateinit var suiteP12Pass: EditText
    private lateinit var suiteAlgoSpinner: Spinner
    private lateinit var suiteValiditySpinner: Spinner
    private lateinit var suiteCustomDays: EditText
    private lateinit var suiteBackdateDays: EditText
    private lateinit var suiteSerialHex: EditText
    private lateinit var suiteIsCaSwitch: MaterialSwitch
    private lateinit var suitePathLenSpinner: Spinner

    // All 9 KeyUsage checkboxes
    private lateinit var cbKuDigSig: CheckBox
    private lateinit var cbKuNonRep: CheckBox
    private lateinit var cbKuKeyEnc: CheckBox
    private lateinit var cbKuDataEnc: CheckBox
    private lateinit var cbKuKeyAgr: CheckBox
    private lateinit var cbKuCertSign: CheckBox
    private lateinit var cbKuCrlSign: CheckBox
    private lateinit var cbKuEncipherOnly: CheckBox
    private lateinit var cbKuDecipherOnly: CheckBox

    // All 16 ExtendedKeyUsage checkboxes
    private lateinit var cbEkuServer: CheckBox
    private lateinit var cbEkuClient: CheckBox
    private lateinit var cbEkuCode: CheckBox
    private lateinit var cbEkuEmail: CheckBox
    private lateinit var cbEkuTime: CheckBox
    private lateinit var cbEkuOcsp: CheckBox
    private lateinit var cbEkuIpsecEnd: CheckBox
    private lateinit var cbEkuIpsec: CheckBox
    private lateinit var cbEkuIpsecUser: CheckBox
    private lateinit var cbEkuEapPpp: CheckBox
    private lateinit var cbEkuEapLan: CheckBox
    private lateinit var cbEkuSmartcard: CheckBox
    private lateinit var cbEkuDocSign: CheckBox
    private lateinit var cbEkuKrbClient: CheckBox
    private lateinit var cbEkuKrbKdc: CheckBox
    private lateinit var cbEkuAny: CheckBox

    // Advanced X.509 v3 Extension fields
    private lateinit var suiteNcPermitted: EditText
    private lateinit var suiteNcExcluded: EditText
    private lateinit var suiteCrlUrl: EditText
    private lateinit var suiteOcspUrl: EditText
    private lateinit var suiteCaIssuersUrl: EditText
    private lateinit var suitePolicyOids: EditText
    private lateinit var swMustStaple: MaterialSwitch
    private lateinit var swEkuCrit: MaterialSwitch
    private lateinit var swSanCrit: MaterialSwitch

    private val validityOptions = listOf(1, 2, 3, 5, 10, 15, 20, 25, 30, 50)
    private val pathLenOptions: List<Pair<String, Int?>> = listOf(
        "CA Path Length: Unlimited" to null,
        "CA Path Length: 0 (Leaf Certs Only)" to 0,
        "CA Path Length: 1 (1 Sub-CA Level)" to 1,
        "CA Path Length: 2 (2 Sub-CA Levels)" to 2,
        "CA Path Length: 3 (3 Sub-CA Levels)" to 3,
        "CA Path Length: 5 (5 Sub-CA Levels)" to 5
    )

    private var availableAlgos: List<CertKeyAlgorithm> = emptyList()
    private var issuerOptions: List<Pair<String, String?>> = listOf("Self-Signed (Standalone / Root CA)" to null)
    private var allItems: List<CertAuditItem> = emptyList()
    private var createdBundles: List<CreatedCertBundle> = emptyList()
    private var visibleRows: List<ListRow> = emptyList()
    private var filterMode: Int = 0 // 0=all, 1=user, 2=system, 3=expiring, 4=keystore, 5=created
    private lateinit var adapter: CertAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.cert_inspector_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_cert_inspector_title)

        modeTabs = findViewById(R.id.cert_mode_tabs)
        tabAudit = findViewById(R.id.tab_cert_audit)
        tabSuite = findViewById(R.id.tab_cert_suite)
        auditContainer = findViewById(R.id.cert_audit_container)
        suiteContainer = findViewById(R.id.cert_suite_container)
        progress = findViewById(R.id.cert_progress)

        headlineView = findViewById(R.id.cert_headline)
        sublineView = findViewById(R.id.cert_subline)
        searchEdit = findViewById(R.id.cert_search)
        chipGroup = findViewById(R.id.cert_filter_group)
        chipCreated = findViewById(R.id.chip_cert_created)
        recycler = findViewById(R.id.cert_list)

        adapter = CertAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        ViewCompat.setOnApplyWindowInsetsListener(suiteContainer) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, (28 * resources.displayMetrics.density).toInt() + nav.bottom)
            insets
        }

        modeTabs.setOnCheckedStateChangeListener { _, checkedIds ->
            val showSuite = checkedIds.firstOrNull() == R.id.tab_cert_suite
            auditContainer.visibility = if (showSuite) View.GONE else View.VISIBLE
            suiteContainer.visibility = if (showSuite) View.VISIBLE else View.GONE
        }

        findViewById<MaterialButton>(R.id.btn_cert_create).setOnClickListener { openCreatorSuite() }
        findViewById<MaterialButton>(R.id.btn_cert_open_lab).setOnClickListener {
            startActivity(Intent(this, CertLabActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btn_cert_refresh).setOnClickListener { loadAudit() }
        findViewById<MaterialButton>(R.id.btn_cert_sys_settings).setOnClickListener {
            val opened = runCatching {
                startActivity(Intent("com.android.settings.TRUSTED_CREDENTIALS"))
            }.isSuccess || runCatching {
                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            }.isSuccess
            if (!opened) {
                Toast.makeText(this, "Could not open Trusted Credentials settings", Toast.LENGTH_SHORT).show()
            }
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            filterMode = when (checkedIds.firstOrNull()) {
                R.id.chip_cert_user -> 1
                R.id.chip_cert_system -> 2
                R.id.chip_cert_expiring -> 3
                R.id.chip_cert_keystore -> 4
                R.id.chip_cert_created -> 5
                else -> 0
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        initCreatorSuiteViews()

        if (intent?.getBooleanExtra("open_suite", false) == true) {
            openCreatorSuite()
        }

        loadAudit()
    }

    private fun openCreatorSuite(issuerBundleId: String? = null, preset: CertPowerPreset? = null) {
        tabSuite.isChecked = true
        auditContainer.visibility = View.GONE
        suiteContainer.visibility = View.VISIBLE
        if (preset != null) {
            val idx = CertPowerPreset.entries.indexOf(preset)
            if (idx >= 0) suitePresetSpinner.setSelection(idx)
        }
        if (issuerBundleId != null) {
            val idx = issuerOptions.indexOfFirst { it.second == issuerBundleId }
            if (idx >= 0) suiteIssuerSpinner.setSelection(idx)
        }
        suiteContainer.smoothScrollTo(0, 0)
    }

    private fun allPowerCheckboxes(): List<CheckBox> = listOf(
        cbKuDigSig, cbKuNonRep, cbKuKeyEnc, cbKuDataEnc, cbKuKeyAgr, cbKuCertSign, cbKuCrlSign,
        cbKuEncipherOnly, cbKuDecipherOnly,
        cbEkuServer, cbEkuClient, cbEkuCode, cbEkuEmail, cbEkuTime, cbEkuOcsp,
        cbEkuIpsecEnd, cbEkuIpsec, cbEkuIpsecUser, cbEkuEapPpp, cbEkuEapLan,
        cbEkuSmartcard, cbEkuDocSign, cbEkuKrbClient, cbEkuKrbKdc, cbEkuAny
    )

    private fun initCreatorSuiteViews() {
        suitePresetSpinner = findViewById(R.id.suite_preset_spinner)
        suitePresetDesc = findViewById(R.id.suite_preset_desc)
        suiteIssuerSpinner = findViewById(R.id.suite_issuer_spinner)
        suiteJcaSummary = findViewById(R.id.suite_jca_summary)
        suiteCn = findViewById(R.id.suite_cn)
        suiteOrg = findViewById(R.id.suite_org)
        suiteOu = findViewById(R.id.suite_ou)
        suiteCountry = findViewById(R.id.suite_country)
        suiteLocality = findViewById(R.id.suite_locality)
        suiteState = findViewById(R.id.suite_state)
        suiteEmail = findViewById(R.id.suite_email)
        suiteSan = findViewById(R.id.suite_san)
        suiteP12Pass = findViewById(R.id.suite_p12_pass)
        suiteAlgoSpinner = findViewById(R.id.suite_algo_spinner)
        suiteValiditySpinner = findViewById(R.id.suite_validity_spinner)
        suiteCustomDays = findViewById(R.id.suite_custom_days)
        suiteBackdateDays = findViewById(R.id.suite_backdate_days)
        suiteSerialHex = findViewById(R.id.suite_serial_hex)
        suiteIsCaSwitch = findViewById(R.id.suite_sw_is_ca)
        suitePathLenSpinner = findViewById(R.id.suite_pathlen_spinner)

        cbKuDigSig = findViewById(R.id.suite_ku_digsig)
        cbKuNonRep = findViewById(R.id.suite_ku_nonrep)
        cbKuKeyEnc = findViewById(R.id.suite_ku_keyenc)
        cbKuDataEnc = findViewById(R.id.suite_ku_dataenc)
        cbKuKeyAgr = findViewById(R.id.suite_ku_keyagr)
        cbKuCertSign = findViewById(R.id.suite_ku_certsign)
        cbKuCrlSign = findViewById(R.id.suite_ku_crlsign)
        cbKuEncipherOnly = findViewById(R.id.suite_ku_encipher_only)
        cbKuDecipherOnly = findViewById(R.id.suite_ku_decipher_only)

        cbEkuServer = findViewById(R.id.suite_eku_server)
        cbEkuClient = findViewById(R.id.suite_eku_client)
        cbEkuCode = findViewById(R.id.suite_eku_code)
        cbEkuEmail = findViewById(R.id.suite_eku_email)
        cbEkuTime = findViewById(R.id.suite_eku_time)
        cbEkuOcsp = findViewById(R.id.suite_eku_ocsp)
        cbEkuIpsecEnd = findViewById(R.id.suite_eku_ipsec_end)
        cbEkuIpsec = findViewById(R.id.suite_eku_ipsec)
        cbEkuIpsecUser = findViewById(R.id.suite_eku_ipsec_user)
        cbEkuEapPpp = findViewById(R.id.suite_eku_eap_ppp)
        cbEkuEapLan = findViewById(R.id.suite_eku_eap_lan)
        cbEkuSmartcard = findViewById(R.id.suite_eku_smartcard)
        cbEkuDocSign = findViewById(R.id.suite_eku_docsign)
        cbEkuKrbClient = findViewById(R.id.suite_eku_krb_client)
        cbEkuKrbKdc = findViewById(R.id.suite_eku_krb_kdc)
        cbEkuAny = findViewById(R.id.suite_eku_any)

        suiteNcPermitted = findViewById(R.id.suite_nc_permitted)
        suiteNcExcluded = findViewById(R.id.suite_nc_excluded)
        suiteCrlUrl = findViewById(R.id.suite_crl_url)
        suiteOcspUrl = findViewById(R.id.suite_ocsp_url)
        suiteCaIssuersUrl = findViewById(R.id.suite_ca_issuers_url)
        suitePolicyOids = findViewById(R.id.suite_policy_oids)
        swMustStaple = findViewById(R.id.suite_sw_must_staple)
        swEkuCrit = findViewById(R.id.suite_sw_eku_crit)
        swSanCrit = findViewById(R.id.suite_sw_san_crit)

        val presets = CertPowerPreset.entries
        suitePresetSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )

        availableAlgos = CertCreatorEngine.availableAlgorithms()
        suiteAlgoSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            availableAlgos.map { "Algorithm: ${it.label}" }
        )
        suiteJcaSummary.text = CertCreatorEngine.listDeviceCryptoProvidersSummary()

        suiteValiditySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            validityOptions.map { "Validity: $it ${if (it == 1) "Year" else "Years"}" }
        )

        suitePathLenSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            pathLenOptions.map { it.first }
        )

        suiteIsCaSwitch.setOnCheckedChangeListener { _, checked ->
            suitePathLenSpinner.isEnabled = checked
            suitePathLenSpinner.alpha = if (checked) 1f else 0.45f
        }

        applyPresetToSuite(presets.first())

        suitePresetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                applyPresetToSuite(presets[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<MaterialButton>(R.id.btn_suite_max_all).setOnClickListener {
            suiteIsCaSwitch.isChecked = true
            suitePathLenSpinner.setSelection(0)
            allPowerCheckboxes().forEach { it.isChecked = true }
            if (suitePolicyOids.text.isNullOrBlank()) suitePolicyOids.setText("2.5.29.32.0")
            Toast.makeText(this, "Enabled all 9 KeyUsage + 16 EKU + Unlimited CA powers", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btn_suite_clear_all).setOnClickListener {
            suiteIsCaSwitch.isChecked = false
            allPowerCheckboxes().forEach { it.isChecked = false }
            cbKuDigSig.isChecked = true
            Toast.makeText(this, "Cleared powers to minimal digitalSignature", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btn_suite_generate).setOnClickListener {
            generateFromSuite()
        }
    }

    private fun applyPresetToSuite(preset: CertPowerPreset) {
        val s = CertCreatorEngine.presetSpec(preset)
        suitePresetDesc.text = preset.subtitle
        suiteCn.setText(s.commonName)
        suiteOrg.setText(s.organization)
        suiteOu.setText(s.organizationalUnit)
        suiteCountry.setText(s.countryCode)
        suiteLocality.setText(s.locality)
        suiteState.setText(s.stateProvince)
        suiteEmail.setText(s.emailAddress)
        suiteSan.setText(s.sanList.joinToString(", "))
        suiteP12Pass.setText(s.p12Password)
        suitePolicyOids.setText(s.policyOids.joinToString(", "))

        val algoIdx = availableAlgos.indexOf(s.algorithm).coerceAtLeast(0)
        suiteAlgoSpinner.setSelection(algoIdx)

        val valIdx = validityOptions.indexOf(s.validityYears).coerceAtLeast(0)
        suiteValiditySpinner.setSelection(valIdx)

        suiteIsCaSwitch.isChecked = s.isCa
        val plIdx = pathLenOptions.indexOfFirst { it.second == s.pathLen }
        suitePathLenSpinner.setSelection(plIdx.coerceAtLeast(0))
        suitePathLenSpinner.isEnabled = s.isCa
        suitePathLenSpinner.alpha = if (s.isCa) 1f else 0.45f

        cbKuDigSig.isChecked = s.kuDigitalSignature
        cbKuNonRep.isChecked = s.kuNonRepudiation
        cbKuKeyEnc.isChecked = s.kuKeyEncipherment
        cbKuDataEnc.isChecked = s.kuDataEncipherment
        cbKuKeyAgr.isChecked = s.kuKeyAgreement
        cbKuCertSign.isChecked = s.kuKeyCertSign
        cbKuCrlSign.isChecked = s.kuCrlSign
        cbKuEncipherOnly.isChecked = s.kuEncipherOnly
        cbKuDecipherOnly.isChecked = s.kuDecipherOnly

        cbEkuServer.isChecked = s.ekuServerAuth
        cbEkuClient.isChecked = s.ekuClientAuth
        cbEkuCode.isChecked = s.ekuCodeSigning
        cbEkuEmail.isChecked = s.ekuEmailProtection
        cbEkuTime.isChecked = s.ekuTimeStamping
        cbEkuOcsp.isChecked = s.ekuOcspSigning
        cbEkuIpsecEnd.isChecked = s.ekuIpsecEndSystem
        cbEkuIpsec.isChecked = s.ekuIpsecTunnel
        cbEkuIpsecUser.isChecked = s.ekuIpsecUser
        cbEkuEapPpp.isChecked = s.ekuEapOverPpp
        cbEkuEapLan.isChecked = s.ekuEapOverLan
        cbEkuSmartcard.isChecked = s.ekuSmartcardLogon
        cbEkuDocSign.isChecked = s.ekuDocumentSigning
        cbEkuKrbClient.isChecked = s.ekuKerberosClient
        cbEkuKrbKdc.isChecked = s.ekuKerberosKdc
        cbEkuAny.isChecked = s.ekuAny
    }

    private fun refreshIssuerSpinner() {
        val caBundles = createdBundles.filter { it.isCa }
        issuerOptions = buildList {
            add("Self-Signed (Standalone / Root CA)" to null)
            caBundles.forEach { ca ->
                add("Chain-Signed by: ${ca.commonName} (${ca.opensslHash})" to ca.id)
            }
        }
        val prevSelected = suiteIssuerSpinner.selectedItemPosition.coerceIn(0, issuerOptions.lastIndex)
        suiteIssuerSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            issuerOptions.map { it.first }
        )
        suiteIssuerSpinner.setSelection(prevSelected)
    }

    private fun generateFromSuite() {
        val issuerId = issuerOptions.getOrNull(suiteIssuerSpinner.selectedItemPosition)?.second
        val chosenAlgo = availableAlgos.getOrElse(suiteAlgoSpinner.selectedItemPosition) { CertKeyAlgorithm.RSA_2048_SHA256 }
        val splitCsv: (EditText) -> List<String> = { et ->
            et.text.toString().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        }
        val spec = CertCreationSpec(
            commonName = suiteCn.text.toString().trim().ifBlank { "Shizuku Xtra Cert" },
            organization = suiteOrg.text.toString().trim(),
            organizationalUnit = suiteOu.text.toString().trim(),
            locality = suiteLocality.text.toString().trim(),
            stateProvince = suiteState.text.toString().trim(),
            countryCode = suiteCountry.text.toString().trim().uppercase().take(2),
            emailAddress = suiteEmail.text.toString().trim(),
            validityYears = validityOptions[suiteValiditySpinner.selectedItemPosition],
            validityDaysOverride = suiteCustomDays.text.toString().trim().toIntOrNull(),
            backdateDays = suiteBackdateDays.text.toString().trim().toIntOrNull() ?: 0,
            customSerialHex = suiteSerialHex.text.toString().trim(),
            algorithm = chosenAlgo,
            isCa = suiteIsCaSwitch.isChecked,
            pathLen = if (suiteIsCaSwitch.isChecked) pathLenOptions[suitePathLenSpinner.selectedItemPosition].second else null,
            issuerBundleId = issuerId,
            kuDigitalSignature = cbKuDigSig.isChecked,
            kuNonRepudiation = cbKuNonRep.isChecked,
            kuKeyEncipherment = cbKuKeyEnc.isChecked,
            kuDataEncipherment = cbKuDataEnc.isChecked,
            kuKeyAgreement = cbKuKeyAgr.isChecked,
            kuKeyCertSign = cbKuCertSign.isChecked,
            kuCrlSign = cbKuCrlSign.isChecked,
            kuEncipherOnly = cbKuEncipherOnly.isChecked,
            kuDecipherOnly = cbKuDecipherOnly.isChecked,
            ekuServerAuth = cbEkuServer.isChecked,
            ekuClientAuth = cbEkuClient.isChecked,
            ekuCodeSigning = cbEkuCode.isChecked,
            ekuEmailProtection = cbEkuEmail.isChecked,
            ekuTimeStamping = cbEkuTime.isChecked,
            ekuOcspSigning = cbEkuOcsp.isChecked,
            ekuIpsecEndSystem = cbEkuIpsecEnd.isChecked,
            ekuIpsecTunnel = cbEkuIpsec.isChecked,
            ekuIpsecUser = cbEkuIpsecUser.isChecked,
            ekuEapOverPpp = cbEkuEapPpp.isChecked,
            ekuEapOverLan = cbEkuEapLan.isChecked,
            ekuSmartcardLogon = cbEkuSmartcard.isChecked,
            ekuDocumentSigning = cbEkuDocSign.isChecked,
            ekuKerberosClient = cbEkuKrbClient.isChecked,
            ekuKerberosKdc = cbEkuKrbKdc.isChecked,
            ekuAny = cbEkuAny.isChecked,
            sanList = splitCsv(suiteSan),
            crlDistributionUrl = suiteCrlUrl.text.toString().trim(),
            aiaOcspUrl = suiteOcspUrl.text.toString().trim(),
            aiaCaIssuersUrl = suiteCaIssuersUrl.text.toString().trim(),
            permittedDomains = splitCsv(suiteNcPermitted),
            excludedDomains = splitCsv(suiteNcExcluded),
            policyOids = splitCsv(suitePolicyOids),
            tlsMustStaple = swMustStaple.isChecked,
            ekuCritical = swEkuCrit.isChecked,
            sanCritical = swSanCrit.isChecked,
            p12Password = suiteP12Pass.text.toString().ifBlank { "shizuku" }
        )

        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val bundle = CertCreatorEngine.generateCertificate(applicationContext, spec)
                progress.visibility = View.GONE
                createdBundles = CertCreatorEngine.listCreatedBundles(applicationContext)
                chipCreated.text = "Created (${createdBundles.size})"
                refreshIssuerSpinner()
                applyFilter()
                showCreatedCertPowersDialog(bundle, justCreated = true)
            } catch (e: Exception) {
                progress.visibility = View.GONE
                Toast.makeText(
                    this@CertInspectorActivity,
                    "Certificate generation failed: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadAudit() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            CertCreatorEngine.ensureMasterPresetSeeded(applicationContext)
            val snap = CertInspectorEngine.inspectTrustStore(applicationContext)
            createdBundles = CertCreatorEngine.listCreatedBundles(applicationContext)
            progress.visibility = View.GONE
            headlineView.text = snap.headline
            headlineView.setTextColor(
                if (snap.userCaCount > 0) ThemeColors.danger(this@CertInspectorActivity)
                else ThemeColors.success(this@CertInspectorActivity)
            )
            sublineView.text = "${snap.subline} · Created Vault: ${createdBundles.size}"
            chipCreated.text = if (createdBundles.isEmpty()) "Created Vault" else "Created (${createdBundles.size})"
            allItems = snap.items
            refreshIssuerSpinner()
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString().orEmpty().trim().lowercase()
        val rows = mutableListOf<ListRow>()

        if (filterMode == 0 || filterMode == 5) {
            createdBundles.filter { b ->
                q.isEmpty() ||
                    b.commonName.lowercase().contains(q) ||
                    b.issuerName.lowercase().contains(q) ||
                    b.powersSummary.lowercase().contains(q) ||
                    b.sha256.lowercase().contains(q) ||
                    b.algorithm.lowercase().contains(q)
            }.forEach { rows.add(ListRow.CreatedCert(it)) }
        }

        if (filterMode != 5) {
            allItems.filter { item ->
                val catOk = when (filterMode) {
                    1 -> item.category == CertCategory.USER_CA
                    2 -> item.category == CertCategory.SYSTEM_CA
                    3 -> item.isExpired || item.isExpiringSoon
                    4 -> item.category == CertCategory.KEYSTORE
                    else -> true
                }
                val qOk = q.isEmpty() ||
                    item.commonName.lowercase().contains(q) ||
                    item.organization.lowercase().contains(q) ||
                    item.issuer.lowercase().contains(q) ||
                    item.sha256.lowercase().contains(q) ||
                    item.alias.lowercase().contains(q)
                catOk && qOk
            }.forEach { rows.add(ListRow.SystemCert(it)) }
        }

        visibleRows = rows
        adapter.notifyDataSetChanged()
    }

    private fun showCreatedCertPowersDialog(bundle: CreatedCertBundle, justCreated: Boolean = false) {
        val header = buildString {
            if (justCreated) appendLine("✓ X.509 v3 Certificate & PKCS#12 Ready!")
            appendLine("Algorithm: ${bundle.algorithm} · Issuer: ${bundle.issuerName}")
            appendLine("Powers: ${bundle.powersSummary}")
            append("SHA-256: ${bundle.sha256.take(47)}…")
        }
        val items = mutableListOf(
            header,
            "Open in Cert Lab Workbench",
            "Inspect Full Decoded X.509 Extensions",
            "Install to Android CA Trust Store (User CA)",
            "Install PKCS#12 Identity (VPN / Wi-Fi / Apps)",
            "Stage to Root / Magisk System CA Store (${bundle.opensslHash}.0)",
            "Export .crt / .der / .key / .p12 to Downloads"
        )
        if (bundle.isCa) {
            items.add("Sign a Subordinate / Leaf Cert with this CA")
        }
        items.add("Copy SHA-256 Fingerprint")
        items.add("Delete Certificate Bundle from Vault")

        MaterialAlertDialogBuilder(this)
            .setTitle(bundle.commonName)
            .setItems(items.toTypedArray()) { _, which ->
                val chosen = items[which]
                when {
                    which == 0 -> {
                        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("Cert Summary", header)
                        )
                        Toast.makeText(this, "Copied cert summary", Toast.LENGTH_SHORT).show()
                    }
                    chosen.startsWith("Open in Cert Lab") -> {
                        startActivity(Intent(this, CertLabActivity::class.java).putExtra("bundle_id", bundle.id))
                    }
                    chosen.startsWith("Inspect Full") -> {
                        val details = CertCreatorEngine.inspectBundleDetails(bundle)
                        MaterialAlertDialogBuilder(this)
                            .setTitle("${bundle.commonName} — X.509 Decode")
                            .setMessage(details)
                            .setPositiveButton("Copy All") { _, _ ->
                                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                                    ClipData.newPlainText("X509 Details", details)
                                )
                                Toast.makeText(this, "Copied X.509 details", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(android.R.string.ok, null)
                            .show()
                    }
                    chosen.startsWith("Install to Android CA") -> runCatching {
                        startActivity(CertCreatorEngine.buildInstallAsCaIntent(bundle))
                    }.onFailure {
                        Toast.makeText(this, "KeyChain CA install unavailable: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                    chosen.startsWith("Install PKCS#12") -> runCatching {
                        if (bundle.p12Bytes.isEmpty()) {
                            Toast.makeText(this, "This certificate has no private key / PKCS#12 bundle", Toast.LENGTH_SHORT).show()
                        } else {
                            startActivity(CertCreatorEngine.buildInstallAsPkcs12Intent(bundle))
                        }
                    }.onFailure {
                        Toast.makeText(this, "KeyChain PKCS#12 install unavailable: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                    chosen.startsWith("Stage to Root") -> {
                        progress.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = CertCreatorEngine.pushToRootSystemCaStore(bundle)
                            progress.visibility = View.GONE
                            MaterialAlertDialogBuilder(this@CertInspectorActivity)
                                .setTitle("System CA Store Staging")
                                .setMessage(msg)
                                .setPositiveButton(android.R.string.ok, null)
                                .show()
                        }
                    }
                    chosen.startsWith("Export") -> {
                        progress.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = CertCreatorEngine.exportToPublicDownloads(bundle)
                            progress.visibility = View.GONE
                            Toast.makeText(this@CertInspectorActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                    chosen.startsWith("Sign a Subordinate") -> {
                        openCreatorSuite(issuerBundleId = bundle.id, preset = CertPowerPreset.TLS_SERVER_MITM)
                        Toast.makeText(this, "Issuer locked to ${bundle.commonName}", Toast.LENGTH_SHORT).show()
                    }
                    chosen.startsWith("Copy SHA-256") -> {
                        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("SHA-256", bundle.sha256)
                        )
                        Toast.makeText(this, "Copied SHA-256 fingerprint", Toast.LENGTH_SHORT).show()
                    }
                    chosen.startsWith("Delete") -> {
                        CertCreatorEngine.deleteBundle(bundle)
                        createdBundles = CertCreatorEngine.listCreatedBundles(applicationContext)
                        chipCreated.text = if (createdBundles.isEmpty()) "Created Vault" else "Created (${createdBundles.size})"
                        refreshIssuerSpinner()
                        applyFilter()
                        Toast.makeText(this, "Deleted ${bundle.commonName}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun showCertDetailDialog(item: CertAuditItem) {
        val details = buildString {
            appendLine("Type: ${item.category.name}")
            appendLine("Alias: ${item.alias}")
            appendLine("Organization: ${item.organization}")
            appendLine("Issuer: ${item.issuer}")
            appendLine("Valid: ${item.validFrom} → ${item.validUntil}")
            if (item.isExpired) appendLine("Status: EXPIRED")
            else if (item.isExpiringSoon) appendLine("Status: EXPIRING SOON (< 180 days)")
            appendLine("Key: ${item.keyInfo}")
            appendLine("Serial: ${item.serialHex}")
            appendLine()
            appendLine("SHA-256 Fingerprint:")
            append(item.sha256)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.commonName)
            .setMessage(details)
            .setPositiveButton("Copy SHA-256") { _, _ ->
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("SHA-256", item.sha256)
                )
                Toast.makeText(this, "Copied SHA-256 fingerprint", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private inner class CertVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val subtitle: TextView,
        val fingerprint: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class CertAdapter : RecyclerView.Adapter<CertVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CertVH {
            val dp = resources.displayMetrics.density
            val card = MaterialCardView(parent.context).apply {
                radius = 14f * dp
                cardElevation = 0f
                strokeWidth = (1f * dp).toInt()
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            }
            val top = LinearLayout(parent.context).apply { orientation = LinearLayout.HORIZONTAL }
            val title = TextView(parent.context).apply {
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding((8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt())
            }
            top.addView(title)
            top.addView(badge)

            val subtitle = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            val fp = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                alpha = 0.78f
                maxLines = 2
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            box.addView(top)
            box.addView(subtitle)
            box.addView(fp)
            card.addView(box)
            return CertVH(card, title, badge, subtitle, fp)
        }

        override fun getItemCount(): Int = visibleRows.size

        override fun onBindViewHolder(holder: CertVH, position: Int) {
            when (val row = visibleRows[position]) {
                is ListRow.CreatedCert -> {
                    val b = row.bundle
                    holder.title.text = b.commonName
                    holder.subtitle.text = "${b.algorithm} · Issuer: ${b.issuerName} · ${b.powersSummary}"
                    holder.fingerprint.text = "SHA-256: ${b.sha256}"
                    holder.badge.text = if (b.isCa) "VAULT CA ★" else "VAULT CERT ★"
                    holder.badge.setTextColor(ThemeColors.info(this@CertInspectorActivity))
                    holder.card.setOnClickListener { showCreatedCertPowersDialog(b) }
                }
                is ListRow.SystemCert -> {
                    val item = row.item
                    holder.title.text = item.commonName
                    holder.subtitle.text = "${item.organization} · Valid until ${item.validUntil}"
                    holder.fingerprint.text = item.sha256

                    val badgeText = when {
                        item.category == CertCategory.USER_CA -> "USER CA ⚠"
                        item.category == CertCategory.KEYSTORE -> "KEYSTORE"
                        item.isExpired -> "EXPIRED"
                        item.isExpiringSoon -> "EXPIRING"
                        else -> "SYSTEM CA"
                    }
                    holder.badge.text = badgeText
                    val color = when {
                        item.riskLevel >= 2 -> ThemeColors.danger(this@CertInspectorActivity)
                        item.riskLevel == 1 -> ThemeColors.warning(this@CertInspectorActivity)
                        item.category == CertCategory.KEYSTORE -> ThemeColors.info(this@CertInspectorActivity)
                        else -> ThemeColors.success(this@CertInspectorActivity)
                    }
                    holder.badge.setTextColor(color)
                    holder.card.setOnClickListener { showCertDetailDialog(item) }
                }
            }
        }
    }
}
