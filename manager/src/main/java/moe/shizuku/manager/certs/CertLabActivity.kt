package moe.shizuku.manager.certs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class CertLabActivity : AppBarActivity() {

    private lateinit var typeTabs: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var labTabTitle: TextView
    private lateinit var labTabDesc: TextView
    private lateinit var certSpinner: Spinner
    private lateinit var certMeta: TextView
    private lateinit var outputConsole: TextView

    // Panels
    private lateinit var panelCa: View
    private lateinit var panelTls: View
    private lateinit var panelMtls: View
    private lateinit var panelCodeSign: View
    private lateinit var panelSmime: View
    private lateinit var panelOcsp: View

    // CA panel
    private lateinit var csrInput: EditText
    private lateinit var csrSans: EditText
    private lateinit var revokedSerials: EditText
    private lateinit var verifyLeafSpinner: Spinner

    // TLS panel
    private lateinit var tlsHostname: EditText
    private lateinit var tlsPort: EditText
    private lateinit var btnTlsToggleServer: MaterialButton
    private lateinit var tlsProbeTarget: EditText

    // Code Sign panel
    private lateinit var codePayload: EditText
    private lateinit var codeSig: EditText

    // S/MIME panel
    private lateinit var smimeMessage: EditText

    // OCSP / TSA panel
    private lateinit var ocspSerial: EditText
    private lateinit var ocspData: EditText
    private lateinit var ocspStatusSpinner: Spinner

    private var allBundles: List<CreatedCertBundle> = emptyList()
    private var filteredBundles: List<CreatedCertBundle> = emptyList()
    private var activeRole: CertUsageRole = CertUsageRole.ROOT_OR_SUB_CA
    private var preselectBundleId: String? = null

    private var localHttpsServer: SSLServerSocket? = null
    private var localHttpsJob: Job? = null
    private var localHttpsPort: Int = 8443

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.cert_lab_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_cert_lab_title)

        preselectBundleId = intent?.getStringExtra("bundle_id")

        typeTabs = findViewById(R.id.lab_type_tabs)
        progress = findViewById(R.id.lab_progress)
        labTabTitle = findViewById(R.id.lab_tab_title)
        labTabDesc = findViewById(R.id.lab_tab_desc)
        certSpinner = findViewById(R.id.lab_cert_spinner)
        certMeta = findViewById(R.id.lab_cert_meta)
        outputConsole = findViewById(R.id.lab_output_console)

        panelCa = findViewById(R.id.panel_lab_ca)
        panelTls = findViewById(R.id.panel_lab_tls)
        panelMtls = findViewById(R.id.panel_lab_mtls)
        panelCodeSign = findViewById(R.id.panel_lab_codesign)
        panelSmime = findViewById(R.id.panel_lab_smime)
        panelOcsp = findViewById(R.id.panel_lab_ocsp)

        csrInput = findViewById(R.id.lab_ca_csr_input)
        csrSans = findViewById(R.id.lab_ca_csr_sans)
        revokedSerials = findViewById(R.id.lab_ca_revoked_serials)
        verifyLeafSpinner = findViewById(R.id.lab_ca_verify_leaf_spinner)

        tlsHostname = findViewById(R.id.lab_tls_hostname)
        tlsPort = findViewById(R.id.lab_tls_port)
        btnTlsToggleServer = findViewById(R.id.btn_lab_tls_toggle_server)
        tlsProbeTarget = findViewById(R.id.lab_tls_probe_target)

        codePayload = findViewById(R.id.lab_code_payload)
        codeSig = findViewById(R.id.lab_code_sig)

        smimeMessage = findViewById(R.id.lab_smime_message)

        ocspSerial = findViewById(R.id.lab_ocsp_serial)
        ocspData = findViewById(R.id.lab_ocsp_data)
        ocspStatusSpinner = findViewById(R.id.lab_ocsp_status_spinner)
        ocspStatusSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("OCSP Status: GOOD", "OCSP Status: REVOKED", "OCSP Status: UNKNOWN")
        )

        val scrollView = findViewById<View>(R.id.lab_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, (28 * resources.displayMetrics.density).toInt() + nav.bottom)
            insets
        }

        findViewById<MaterialButton>(R.id.btn_lab_open_suite).setOnClickListener {
            startActivity(Intent(this, CertInspectorActivity::class.java).putExtra("open_suite", true))
        }

        findViewById<MaterialButton>(R.id.btn_lab_copy_output).setOnClickListener {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                ClipData.newPlainText("Cert Lab Output", outputConsole.text)
            )
            Toast.makeText(this, "Copied cryptographic output", Toast.LENGTH_SHORT).show()
        }

        typeTabs.setOnCheckedStateChangeListener { _, checkedIds ->
            val role = when (checkedIds.firstOrNull()) {
                R.id.tab_lab_tls -> CertUsageRole.TLS_SERVER
                R.id.tab_lab_mtls -> CertUsageRole.CLIENT_MTLS
                R.id.tab_lab_codesign -> CertUsageRole.CODE_SIGNING
                R.id.tab_lab_smime -> CertUsageRole.SMIME_DOC
                R.id.tab_lab_ocsp -> CertUsageRole.OCSP_TSA
                else -> CertUsageRole.ROOT_OR_SUB_CA
            }
            switchTab(role)
        }

        certSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateSelectedCertMeta()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        wireCaActions()
        wireTlsActions()
        wireMtlsActions()
        wireCodeSignActions()
        wireSmimeActions()
        wireOcspActions()

        reloadVaultBundles()
    }

    override fun onResume() {
        super.onResume()
        reloadVaultBundles()
    }

    override fun onDestroy() {
        stopLocalHttpsServer()
        super.onDestroy()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun reloadVaultBundles() {
        lifecycleScope.launch {
            CertCreatorEngine.ensureMasterPresetSeeded(applicationContext)
            allBundles = CertCreatorEngine.listCreatedBundles(applicationContext)
            refreshBundleSpinners()
        }
    }

    private fun switchTab(role: CertUsageRole) {
        activeRole = role
        panelCa.visibility = if (role == CertUsageRole.ROOT_OR_SUB_CA) View.VISIBLE else View.GONE
        panelTls.visibility = if (role == CertUsageRole.TLS_SERVER) View.VISIBLE else View.GONE
        panelMtls.visibility = if (role == CertUsageRole.CLIENT_MTLS) View.VISIBLE else View.GONE
        panelCodeSign.visibility = if (role == CertUsageRole.CODE_SIGNING) View.VISIBLE else View.GONE
        panelSmime.visibility = if (role == CertUsageRole.SMIME_DOC) View.VISIBLE else View.GONE
        panelOcsp.visibility = if (role == CertUsageRole.OCSP_TSA) View.VISIBLE else View.GONE

        when (role) {
            CertUsageRole.ROOT_OR_SUB_CA -> {
                labTabTitle.text = "CA Authority, CSR & CRL Engine"
                labTabDesc.text = "Sign PKCS#10 Certificate Signing Requests, issue RFC 5280 X.509 v2 CRLs, and cryptographically verify certificate chains."
            }
            CertUsageRole.TLS_SERVER -> {
                labTabTitle.text = "TLS / Local Loopback HTTPS Lab"
                labTabDesc.text = "Run a local 127.0.0.1 HTTPS test server with your Vault cert, mint CA-signed TLS leaves, and inspect live peer TLS chains & ciphers."
            }
            CertUsageRole.CLIENT_MTLS -> {
                labTabTitle.text = "Mutual-TLS (mTLS) / VPN / 802.1X"
                labTabDesc.text = "Test bidirectional client certificate authentication over loopback TLS and deploy PKCS#12 identities to Android VPN/Wi-Fi KeyChain."
            }
            CertUsageRole.CODE_SIGNING -> {
                labTabTitle.text = "Code Signing & Artifact Verifier"
                labTabDesc.text = "Generate cryptographic detached signatures for scripts, APKs, or manifests and verify tamper resistance against your public key."
            }
            CertUsageRole.SMIME_DOC -> {
                labTabTitle.text = "S/MIME Email & Document Crypto"
                labTabDesc.text = "Sign documents for non-repudiation and run RSA-OAEP-SHA256 / ECIES (ECDH + AES-256-GCM) asymmetric encrypt-decrypt round-trips."
            }
            CertUsageRole.OCSP_TSA -> {
                labTabTitle.text = "OCSP Responder & Timestamp Authority"
                labTabDesc.text = "Issue signed RFC 3161 SHA-256 timestamp tokens and signed RFC 6960 OCSP GOOD/REVOKED responder status proofs."
            }
        }
        refreshBundleSpinners()
    }

    private fun refreshBundleSpinners() {
        val matching = allBundles.filter { activeRole in it.roles }
        filteredBundles = matching.ifEmpty { allBundles }

        val labels = if (filteredBundles.isEmpty()) {
            listOf("(No Vault certificates — tap + Mint Cert)")
        } else {
            filteredBundles.map { b ->
                val tag = if (b.isCa) "[CA]" else "[CERT]"
                "$tag ${b.commonName} (${b.algorithm})"
            }
        }
        certSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)

        val targetId = preselectBundleId
        if (targetId != null) {
            val idx = filteredBundles.indexOfFirst { it.id == targetId }
            if (idx >= 0) {
                certSpinner.setSelection(idx)
                preselectBundleId = null
            }
        }

        verifyLeafSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            if (allBundles.isEmpty()) listOf("(No Vault certs)") else allBundles.map { "${it.commonName} (by ${it.issuerName})" }
        )

        updateSelectedCertMeta()
    }

    private fun selectedBundle(): CreatedCertBundle? =
        filteredBundles.getOrNull(certSpinner.selectedItemPosition)

    private fun updateSelectedCertMeta() {
        val b = selectedBundle()
        certMeta.text = if (b == null) {
            "Tap '+ Mint Cert' to generate a certificate in the Creator Suite."
        } else {
            "Issuer: ${b.issuerName} · Powers: ${b.powersSummary}\nSHA-256: ${b.sha256.take(47)}…"
        }
    }

    // ─── Tab 1: CA / CSR / CRL ────────────────────────────────────────────────

    private fun wireCaActions() {
        findViewById<MaterialButton>(R.id.btn_lab_gen_sample_csr).setOnClickListener {
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val pem = CertCreatorEngine.generateSampleCsrPem("service.shizuku.local")
                progress.visibility = View.GONE
                csrInput.setText(pem)
                outputConsole.text = "Generated fresh ECDSA P-256 PKCS#10 CSR.\nTap 'Sign CSR with CA' to issue a CA-signed certificate."
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_sign_csr).setOnClickListener {
            val ca = selectedBundle() ?: return@setOnClickListener
            val pem = csrInput.text.toString().trim()
            if (pem.isBlank()) {
                Toast.makeText(this, "Paste a PEM CSR or tap Sample CSR first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val sans = csrSans.text.toString().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, msg) = CertCreatorEngine.signCsrWithCa(applicationContext, pem, ca.id, 2, false, sans)
                progress.visibility = View.GONE
                outputConsole.text = msg
                if (ok) reloadVaultBundles()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_gen_crl).setOnClickListener {
            val ca = selectedBundle() ?: return@setOnClickListener
            val serials = revokedSerials.text.toString().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.generateSignedCrl(applicationContext, ca.id, serials)
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_verify_chain).setOnClickListener {
            val ca = selectedBundle() ?: return@setOnClickListener
            val leaf = allBundles.getOrNull(verifyLeafSpinner.selectedItemPosition) ?: return@setOnClickListener
            outputConsole.text = CertCreatorEngine.verifyCertificateChain(leaf, ca)
        }
    }

    // ─── Tab 2: TLS / Local Loopback HTTPS Server & Peer Inspector ────────────

    private fun wireTlsActions() {
        btnTlsToggleServer.setOnClickListener {
            if (localHttpsServer != null) {
                stopLocalHttpsServer()
                outputConsole.text = "Stopped local loopback HTTPS server on 127.0.0.1:$localHttpsPort."
            } else {
                val bundle = selectedBundle() ?: return@setOnClickListener
                val port = tlsPort.text.toString().toIntOrNull()?.coerceIn(1025, 65530) ?: 8443
                startLocalHttpsServer(bundle, port)
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_tls_handshake).setOnClickListener {
            val bundle = selectedBundle() ?: return@setOnClickListener
            val port = tlsPort.text.toString().toIntOrNull()?.coerceIn(1025, 65530) ?: 8443
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val report = runLoopbackTlsSelfTest(bundle, port)
                progress.visibility = View.GONE
                outputConsole.text = report
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_tls_mint_leaf).setOnClickListener {
            val host = tlsHostname.text.toString().trim().ifBlank { "localhost" }
            val ca = allBundles.firstOrNull { it.isCa }
            val spec = CertCreatorEngine.presetSpec(
                CertPowerPreset.TLS_SERVER_MITM,
                cn = host,
                sanRaw = "$host, localhost, 127.0.0.1, ::1"
            ).copy(issuerBundleId = ca?.id)
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val minted = runCatching { CertCreatorEngine.generateCertificate(applicationContext, spec) }
                progress.visibility = View.GONE
                minted.onSuccess { b ->
                    preselectBundleId = b.id
                    reloadVaultBundles()
                    outputConsole.text = "Minted CA-Signed TLS Leaf ✓\nSubject: ${b.commonName}\nIssuer : ${b.issuerName}\nAlgo   : ${b.algorithm}\nSHA-256: ${b.sha256}"
                }.onFailure { e ->
                    outputConsole.text = "Failed to mint leaf: ${e.message}"
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_tls_probe).setOnClickListener {
            val raw = tlsProbeTarget.text.toString().trim().ifBlank { "127.0.0.1:8443" }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val report = inspectPeerTlsChain(raw)
                progress.visibility = View.GONE
                outputConsole.text = report
            }
        }
    }

    private fun startLocalHttpsServer(bundle: CreatedCertBundle, port: Int) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val started = withContext(Dispatchers.IO) {
                runCatching {
                    val sslCtx = buildSslContextFromBundle(bundle, trustBundle = bundle)
                    val ssf = sslCtx.serverSocketFactory
                    val srv = ssf.createServerSocket(port, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
                    localHttpsServer = srv
                    localHttpsPort = port
                    srv
                }
            }
            progress.visibility = View.GONE
            started.onSuccess { srv ->
                btnTlsToggleServer.text = "Stop HTTPS (:$port)"
                tlsProbeTarget.setText("127.0.0.1:$port")
                outputConsole.text = "Local Loopback HTTPS Server RUNNING ✓\nEndpoint: https://127.0.0.1:$port/\nCert CN : ${bundle.commonName}\nAlgo    : ${bundle.algorithm}\n\nTap 'Test Handshake' or 'Inspect Peer TLS Chain' to verify TLSv1.3 negotiation."
                localHttpsJob = lifecycleScope.launch(Dispatchers.IO) {
                    while (isActive && !srv.isClosed) {
                        val sock = runCatching { srv.accept() as SSLSocket }.getOrNull() ?: break
                        launch {
                            runCatching {
                                sock.soTimeout = 4000
                                sock.startHandshake()
                                val reader = BufferedReader(InputStreamReader(sock.inputStream))
                                val reqLine = reader.readLine().orEmpty()
                                val body = """{"status":"ok","server":"Shizuku Xtra Cert Lab Loopback TLS","cert":"${bundle.commonName}","protocol":"${sock.session.protocol}","cipher":"${sock.session.cipherSuite}","request":"$reqLine"}"""
                                val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                                sock.outputStream.write(resp.toByteArray())
                                sock.outputStream.flush()
                            }
                            runCatching { sock.close() }
                        }
                    }
                }
            }.onFailure { e ->
                outputConsole.text = "Could not start loopback HTTPS server: ${e.message}"
            }
        }
    }

    private fun stopLocalHttpsServer() {
        localHttpsJob?.cancel()
        localHttpsJob = null
        runCatching { localHttpsServer?.close() }
        localHttpsServer = null
        if (::btnTlsToggleServer.isInitialized) {
            btnTlsToggleServer.text = "Start Local HTTPS"
        }
    }

    private suspend fun runLoopbackTlsSelfTest(bundle: CreatedCertBundle, port: Int): String =
        withContext(Dispatchers.IO) {
            val wasRunning = localHttpsServer != null
            var tempSrv: SSLServerSocket? = null
            val targetPort = if (wasRunning) localHttpsPort else port
            try {
                val sslCtx = buildSslContextFromBundle(bundle, trustBundle = bundle)
                if (!wasRunning) {
                    tempSrv = sslCtx.serverSocketFactory
                        .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
                }
                val activePort = tempSrv?.localPort ?: targetPort
                if (tempSrv != null) {
                    val srvRef = tempSrv
                    launch {
                        runCatching {
                            val s = srvRef.accept() as SSLSocket
                            s.startHandshake()
                            s.outputStream.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                            s.outputStream.flush()
                            s.close()
                        }
                    }
                }
                val client = sslCtx.socketFactory.createSocket("127.0.0.1", activePort) as SSLSocket
                client.soTimeout = 4000
                client.startHandshake()
                val session = client.session
                val peers = session.peerCertificates.filterIsInstance<X509Certificate>()
                client.outputStream.write("GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                client.outputStream.flush()
                val respLine = BufferedReader(InputStreamReader(client.inputStream)).readLine().orEmpty()
                client.close()

                buildString {
                    appendLine("LOOPBACK TLS HANDSHAKE VERIFIED ✓")
                    appendLine("Endpoint : https://127.0.0.1:$activePort")
                    appendLine("Protocol : ${session.protocol}")
                    appendLine("Cipher   : ${session.cipherSuite}")
                    appendLine("HTTP Resp: $respLine")
                    appendLine("Chain (${peers.size}):")
                    peers.forEachIndexed { idx, c ->
                        appendLine("  [$idx] ${c.subjectX500Principal.name}")
                    }
                }
            } catch (e: Exception) {
                "TLS handshake test failed: ${e.message}"
            } finally {
                runCatching { tempSrv?.close() }
            }
        }

    private suspend fun inspectPeerTlsChain(target: String): String = withContext(Dispatchers.IO) {
        val parts = target.removePrefix("https://").substringBefore("/").split(":")
        val host = parts[0].trim()
        val port = parts.getOrNull(1)?.toIntOrNull() ?: 443
        runCatching {
            val captureTm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(captureTm), SecureRandom()) }
            val sock = ctx.socketFactory.createSocket(host, port) as SSLSocket
            sock.soTimeout = 5000
            sock.startHandshake()
            val session = sock.session
            val certs = session.peerCertificates.filterIsInstance<X509Certificate>()
            sock.close()
            buildString {
                appendLine("PEER TLS CHAIN INSPECTED ($host:$port)")
                appendLine("Protocol : ${session.protocol}")
                appendLine("Cipher   : ${session.cipherSuite}")
                appendLine("Certs    : ${certs.size}")
                certs.forEachIndexed { i, c ->
                    val sha = MessageDigest.getInstance("SHA-256").digest(c.encoded)
                        .joinToString(":") { "%02X".format(it) }
                    appendLine()
                    appendLine("[$i] Subject: ${c.subjectX500Principal.name}")
                    appendLine("    Issuer : ${c.issuerX500Principal.name}")
                    appendLine("    Valid  : ${c.notBefore} -> ${c.notAfter}")
                    appendLine("    SigAlg : ${c.sigAlgName}")
                    appendLine("    SHA-256: ${sha.take(47)}…")
                }
            }
        }.getOrElse { "Peer TLS probe failed ($host:$port): ${it.message}" }
    }

    // ─── Tab 3: Mutual TLS (mTLS) / VPN ───────────────────────────────────────

    private fun wireMtlsActions() {
        findViewById<MaterialButton>(R.id.btn_lab_mtls_test).setOnClickListener {
            val clientBundle = selectedBundle() ?: return@setOnClickListener
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val report = runMutualTlsTest(clientBundle)
                progress.visibility = View.GONE
                outputConsole.text = report
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_mtls_install_p12).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            if (b.p12Bytes.isEmpty()) {
                Toast.makeText(this, "Selected cert has no PKCS#12 private key bundle", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runCatching { startActivity(CertCreatorEngine.buildInstallAsPkcs12Intent(b)) }
                .onFailure { Toast.makeText(this, "KeyChain error: ${it.message}", Toast.LENGTH_LONG).show() }
        }

        findViewById<MaterialButton>(R.id.btn_lab_mtls_export).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.exportToPublicDownloads(b)
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }
    }

    private suspend fun runMutualTlsTest(clientBundle: CreatedCertBundle): String = withContext(Dispatchers.IO) {
        var srv: SSLServerSocket? = null
        try {
            val caBundle = allBundles.firstOrNull { it.isCa } ?: clientBundle
            val serverCtx = buildSslContextFromBundle(serverOrClient = caBundle, trustBundle = clientBundle, extraTrust = caBundle)
            val clientCtx = buildSslContextFromBundle(serverOrClient = clientBundle, trustBundle = caBundle)

            srv = (serverCtx.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
                needClientAuth = true
            }
            val port = srv.localPort
            var verifiedClientDn = ""
            val serverJob = launch {
                val accepted = srv.accept() as SSLSocket
                accepted.soTimeout = 4000
                accepted.startHandshake()
                val peerClient = accepted.session.peerCertificates.firstOrNull() as? X509Certificate
                verifiedClientDn = peerClient?.subjectX500Principal?.name.orEmpty()
                accepted.close()
            }

            val clientSock = clientCtx.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
            clientSock.soTimeout = 4000
            clientSock.startHandshake()
            val proto = clientSock.session.protocol
            val cipher = clientSock.session.cipherSuite
            val peerServer = (clientSock.session.peerCertificates.firstOrNull() as? X509Certificate)?.subjectX500Principal?.name.orEmpty()
            clientSock.close()
            serverJob.join()

            buildString {
                appendLine("MUTUAL TLS (mTLS) CLIENT AUTH VERIFIED ✓")
                appendLine("Protocol          : $proto")
                appendLine("Cipher Suite      : $cipher")
                appendLine("Server Verified   : $peerServer")
                appendLine("Client Verified   : $verifiedClientDn")
                appendLine("Client Auth Mode  : needClientAuth = true (Bidirectional X.509)")
            }
        } catch (e: Exception) {
            "mTLS handshake failed: ${e.message}"
        } finally {
            runCatching { srv?.close() }
        }
    }

    private fun buildSslContextFromBundle(
        serverOrClient: CreatedCertBundle,
        trustBundle: CreatedCertBundle,
        extraTrust: CreatedCertBundle? = null
    ): SSLContext {
        val pair = CertCreatorEngine.loadCertAndKey(applicationContext, serverOrClient.id)
            ?: error("Selected certificate '${serverOrClient.commonName}' has no private key.")
        val pass = "shizuku".toCharArray()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            val issuerX509 = allBundles.firstOrNull { it.commonName == serverOrClient.issuerName && it.id != serverOrClient.id }
                ?.let { CertCreatorEngine.loadX509(it) }
            val chain = if (issuerX509 != null) arrayOf(pair.first, issuerX509) else arrayOf(pair.first)
            setKeyEntry("key", pair.second, pass, chain)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass) }

        val ts = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            CertCreatorEngine.loadX509(trustBundle)?.let { setCertificateEntry("trust1", it) }
            extraTrust?.let { CertCreatorEngine.loadX509(it) }?.let { setCertificateEntry("trust2", it) }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ts) }

        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, tmf.trustManagers, SecureRandom())
        }
    }

    // ─── Tab 4: Code Signing ──────────────────────────────────────────────────

    private fun wireCodeSignActions() {
        findViewById<MaterialButton>(R.id.btn_lab_code_sign).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            val payload = codePayload.text.toString().toByteArray(Charsets.UTF_8)
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, msg) = CertCreatorEngine.signPayloadWithBundle(applicationContext, b.id, payload)
                progress.visibility = View.GONE
                outputConsole.text = msg
                if (ok) {
                    val b64Line = msg.lines().lastOrNull().orEmpty()
                    codeSig.setText(b64Line)
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_code_verify).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            val payload = codePayload.text.toString().toByteArray(Charsets.UTF_8)
            val sig = codeSig.text.toString().trim()
            if (sig.isBlank()) {
                Toast.makeText(this, "Sign a payload or paste a Base64 signature first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.verifyPayloadWithBundle(b, payload, sig)
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }
    }

    // ─── Tab 5: S/MIME & Document Crypto ──────────────────────────────────────

    private fun wireSmimeActions() {
        findViewById<MaterialButton>(R.id.btn_lab_smime_encrypt).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            val msgText = smimeMessage.text.toString().ifBlank { "Shizuku Xtra Secure Payload" }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.encryptDecryptWithBundle(applicationContext, b.id, msgText)
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_smime_sign).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            val msgText = smimeMessage.text.toString().ifBlank { "Shizuku Xtra Secure Document" }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.signPayloadWithBundle(applicationContext, b.id, msgText.toByteArray())
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }
    }

    // ─── Tab 6: OCSP / TSA ────────────────────────────────────────────────────

    private fun wireOcspActions() {
        findViewById<MaterialButton>(R.id.btn_lab_issue_tsa_ocsp).setOnClickListener {
            val b = selectedBundle() ?: return@setOnClickListener
            val serial = ocspSerial.text.toString().trim()
            val data = ocspData.text.toString().ifBlank { "Shizuku Xtra Checkpoint" }
            val status = when (ocspStatusSpinner.selectedItemPosition) {
                1 -> "REVOKED"
                2 -> "UNKNOWN"
                else -> "GOOD"
            }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = CertCreatorEngine.issueSignedTimestampAndOcsp(
                    applicationContext, b.id, serial, data, status
                )
                progress.visibility = View.GONE
                outputConsole.text = msg
            }
        }
    }
}
