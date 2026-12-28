package uk.co.dbak91.netbyapp

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AppEntry(val appName: String, val packageName: String, val uid: Int)

class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN_CONSENT = 4001
        private const val REQ_WELCOME = 4002
        private const val MENU_SETUP = 1

        private const val LOW_BATTERY_CUTOFF_PCT = 20
        private const val MAX_LOG_ENTRIES = 60
        private const val SAMPLE_INTERVAL_MS = 10_000L
    }

    private var latestSnapshot = FirewallSnapshot(
        isRunning = false,
        statusMessage = "Firewall is inactive",
        activeTransport = "Global",
        droppedPackets = 0L,
        droppedBytes = 0L
    )

    private val vpnStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != NetByAppVpnService.ACTION_STATUS_BROADCAST) return
            latestSnapshot = FirewallSnapshot(
                isRunning = intent.getBooleanExtra(NetByAppVpnService.EXTRA_IS_RUNNING, false),
                statusMessage = intent.getStringExtra(NetByAppVpnService.EXTRA_STATUS_MSG) ?: "Inactive",
                activeTransport = intent.getStringExtra(NetByAppVpnService.EXTRA_TRANSPORT) ?: "Global",
                droppedPackets = intent.getLongExtra(NetByAppVpnService.EXTRA_DROPPED_PKTS, 0L),
                droppedBytes = intent.getLongExtra(NetByAppVpnService.EXTRA_DROPPED_BYTES, 0L)
            )
            isTransitioning = false
            refreshStatus()
        }
    }

    private lateinit var prefs: FirewallPrefs
    private lateinit var trafficMonitor: TrafficMonitor

    private var globalSelected = mutableSetOf<String>()
    private var wifiSelected = mutableSetOf<String>()
    private var mobileSelected = mutableSetOf<String>()

    private lateinit var statusCard: LinearLayout
    private lateinit var statePill: TextView
    private lateinit var statusDetailLabel: TextView
    private lateinit var statsLabel: TextView
    private lateinit var modeSummaryLabel: TextView
    private lateinit var toggleFirewallButton: Button
    private lateinit var applyRulesButton: Button

    // Collapsible "Show other options" + optional monitoring/logs
    private lateinit var monitoringSwitch: Switch
    private lateinit var logsSwitch: Switch
    private lateinit var autoOffSpinner: Spinner
    private lateinit var monitoringStatusLabel: TextView
    private lateinit var sampleNowButton: Button
    private lateinit var logPanel: LinearLayout
    private lateinit var logEntriesContainer: LinearLayout
    private lateinit var manualPackageEntry: EditText

    private lateinit var sortByUsageButton: Button
    private lateinit var listHeadingLabel: TextView
    private lateinit var appListContainer: LinearLayout

    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiTicker = object : Runnable {
        override fun run() {
            requestVpnStatus()
            refreshStatus()
            tickMonitoringSafeguards()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private var isTransitioning = false
    private var hasUnappliedChanges = false

    // Monitoring session state (OFF by default, never auto-enabled across restarts)
    private var monitoringActive = false
    private var suppressMonitoringToggle = false
    private var sortByUsage = false
    private var monitoringExpiresAtMs = 0L
    private var lastSampleMs = 0L
    private var cachedApps: List<AppEntry> = emptyList()
    private var last24hStats: Map<Int, AppTrafficStats> = emptyMap()
    private var sessionBaselineStats: Map<Int, AppTrafficStats> = emptyMap()
    private var previousSampleStats: Map<Int, AppTrafficStats> = emptyMap()
    private val sessionDeltaStats = HashMap<Int, AppTrafficStats>()
    private val uidStatsLabels = HashMap<Int, TextView>()
    private val activityLog = ArrayList<TrafficLogEntry>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        Dbak91Splash.restoreTheme(this)
        super.onCreate(savedInstanceState)
        Dbak91Splash.restoreBackground(this)
        title = "NetByApp â€” Firewall"

        prefs = FirewallPrefs(this)
        trafficMonitor = TrafficMonitor(this)
        globalSelected = prefs.getGlobalPackages()
        wifiSelected = prefs.getWifiPackages()
        mobileSelected = prefs.getMobilePackages()

        buildUi()

        if (!prefs.isOnboardingComplete) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, WelcomeActivity::class.java), REQ_WELCOME)
        } else {
            applyConfiguredModes()
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(NetByAppVpnService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(vpnStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(vpnStatusReceiver, filter)
        }
        requestVpnStatus()
        refreshStatus()
        uiHandler.removeCallbacks(uiTicker)
        uiHandler.post(uiTicker)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiTicker)
        try {
            unregisterReceiver(vpnStatusReceiver)
        } catch (_: Exception) {
        }
    }

    private fun requestVpnStatus() {
        // Explicit intra-app broadcast: if :vpn is running, it replies immediately with live stats;
        // if :vpn is NOT running, this is a harmless no-op that never starts :vpn.
        sendBroadcast(Intent(NetByAppVpnService.ACTION_REQUEST_STATUS).setPackage(packageName))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_SETUP, 0, "Setup").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_SETUP) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, WelcomeActivity::class.java), REQ_WELCOME)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    @Deprecated("Using native Activity without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_WELCOME -> applyConfiguredModes()
            REQ_VPN_CONSENT -> {
                if (resultCode == RESULT_OK) {
                    launchVpnService()
                } else {
                    isTransitioning = false
                    refreshStatus()
                    AlertDialog.Builder(this)
                        .setTitle("VPN Permission Denied")
                        .setMessage("Android VPN consent is required to create the local blackhole interface.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        applySystemBarInsets(root, dp(16))

        // --- Status Card ---
        statePill = TextView(this).apply {
            text = "â— STOPPED"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = roundedRect("#C62828", null, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        statusDetailLabel = TextView(this).apply {
            text = "Firewall is inactive"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#7F1D1D"))
            setPadding(0, dp(6), 0, dp(2))
        }

        statsLabel = TextView(this).apply {
            text = "Dropped: 0 packets (0 B)"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#475569"))
        }

        modeSummaryLabel = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(0, dp(4), 0, 0)
        }

        statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedRect("#FEF2F2", "#EF9A9A", 12, 2)
            addView(statePill)
            addView(statusDetailLabel)
            addView(statsLabel)
            addView(modeSummaryLabel)
        }
        root.addView(statusCard, matchWrap(bottomDp = 10))

        // --- Primary Toggle + Apply Row ---
        toggleFirewallButton = Button(this).apply {
            text = "Start Firewall"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = roundedRect("#2E7D32", null, 8)
            setOnClickListener { onToggleFirewallClicked() }
        }

        applyRulesButton = Button(this).apply {
            text = "Apply Changes"
            setTextColor(Color.parseColor("#64748B"))
            background = roundedRect("#E2E8F0", null, 8)
            isEnabled = false
            setOnClickListener { startOrApplyRules("â— APPLYING...", "Rebuilding local VPN with updated rules...") }
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(toggleFirewallButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) })
            addView(applyRulesButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(46)))
        }
        root.addView(buttonRow, matchWrap(bottomDp = 10))

        // --- Collapsible "Show other options â–¸" ---
        val otherOptionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val otherOptionsToggle = TextView(this).apply {
            text = "Show other options â–¸"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect("#F1F5F9", "#CBD5E1", 8, 1)
            setOnClickListener {
                val expand = otherOptionsContainer.visibility != View.VISIBLE
                otherOptionsContainer.visibility = if (expand) View.VISIBLE else View.GONE
                text = if (expand) "Hide other options â–¾" else "Show other options â–¸"
            }
        }
        root.addView(otherOptionsToggle, matchWrap(bottomDp = 8))

        // Build content inside otherOptionsContainer: Boot Persistence + Monitoring Card + Log Panel + Manual Package + Disclosure
        otherOptionsContainer.addView(buildBootPersistenceCard(), matchWrap(bottomDp = 8))
        otherOptionsContainer.addView(buildMonitoringCard(), matchWrap(bottomDp = 8))
        logPanel = buildLogPanel()
        otherOptionsContainer.addView(logPanel, matchWrap(bottomDp = 8))
        otherOptionsContainer.addView(buildManualPackageSection(), matchWrap(bottomDp = 8))
        otherOptionsContainer.addView(TextView(this).apply {
            text = "Local VPN: Routes blocked apps into an on-device blackhole TUN. Zero INTERNET permission â€” no remote server, no data leaves your device."
            textSize = 11f
            setTextColor(Color.parseColor("#64748B"))
        }, matchWrap(bottomDp = 8))

        root.addView(otherOptionsContainer, matchWrap(bottomDp = 6))

        // Divider
        root.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#E2E8F0"))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { bottomMargin = dp(10) })

        // --- App List Actions + Heading + List (immediately visible!) ---
        val reloadBtn = Button(this).apply {
            text = "Reload Apps"
            textSize = 12f
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedRect("#E2E8F0", null, 8)
            setOnClickListener { loadAndRenderApps() }
        }

        sortByUsageButton = Button(this).apply {
            text = "Sort: Aâ€“Z"
            textSize = 12f
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedRect("#E2E8F0", null, 8)
            setOnClickListener {
                sortByUsage = !sortByUsage
                text = if (sortByUsage) "Sort: Top Data" else "Sort: Aâ€“Z"
                renderAppList()
            }
        }

        val listActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(reloadBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)).apply { marginEnd = dp(8) })
            addView(sortByUsageButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)))
        }
        root.addView(listActionsRow, matchWrap(bottomDp = 8))

        listHeadingLabel = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }
        root.addView(listHeadingLabel, matchWrap(bottomDp = 8))

        appListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(appListContainer, matchWrap())

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun buildBootPersistenceCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect("#F8FAFC", "#CBD5E1", 10, 1)
        }

        val bootSwitch = Switch(this).apply {
            isChecked = prefs.bootPersistenceEnabled
            setOnCheckedChangeListener { _, isChecked ->
                prefs.bootPersistenceEnabled = isChecked
            }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = "Silent Boot Persistence"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0F172A"))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Silently resume firewall after reboot & unlock (only if running before reboot)"
                    textSize = 11f
                    setTextColor(Color.parseColor("#475569"))
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(bootSwitch)
        }
        card.addView(row, matchWrap())
        return card
    }

    private fun buildMonitoringCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect("#F8FAFC", "#CBD5E1", 10, 1)
        }

        monitoringSwitch = Switch(this).apply {
            isChecked = false
            setOnCheckedChangeListener { _, isChecked -> onMonitoringToggled(isChecked) }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = "Allowed-App Usage Monitor (Optional)"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0F172A"))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Kernel bytes & packets â€¢ Higher battery use"
                    textSize = 11f
                    setTextColor(Color.parseColor("#C2410C"))
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(monitoringSwitch)
        }
        card.addView(headerRow, matchWrap(bottomDp = 8))

        autoOffSpinner = Spinner(this).apply {
            val labels = listOf("15 min", "30 min", "60 min")
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(when {
                prefs.autoOffMinutes <= 15 -> 0
                prefs.autoOffMinutes <= 30 -> 1
                else -> 2
            })
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.autoOffMinutes = when (pos) {
                        0 -> 15
                        2 -> 60
                        else -> 30
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        sampleNowButton = Button(this).apply {
            text = "Sample"
            textSize = 12f
            isEnabled = false
            setOnClickListener { sampleTrafficStats(force = true) }
        }

        val safeguardRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "Auto-off:"
                textSize = 12f
                setTextColor(Color.parseColor("#334155"))
            })
            addView(autoOffSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sampleNowButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)))
        }
        card.addView(safeguardRow, matchWrap(bottomDp = 6))

        logsSwitch = Switch(this).apply {
            isChecked = prefs.logsEnabled
            setOnCheckedChangeListener { _, isChecked ->
                prefs.logsEnabled = isChecked
                logPanel.visibility = if (isChecked) View.VISIBLE else View.GONE
            }
        }
        val logsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "Record Activity Log (spikes, max $MAX_LOG_ENTRIES)"
                textSize = 12f
                setTextColor(Color.parseColor("#334155"))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(logsSwitch)
        }
        card.addView(logsRow, matchWrap(bottomDp = 6))

        monitoringStatusLabel = TextView(this).apply {
            text = "Monitoring OFF â€¢ Uses Android kernel stats (no VPN proxying). Auto-offs on timer, â‰¤20% battery, or Battery Saver."
            textSize = 11f
            setTextColor(Color.parseColor("#64748B"))
        }
        card.addView(monitoringStatusLabel, matchWrap())
        return card
    }

    private fun buildLogPanel(): LinearLayout {
        logEntriesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val clearBtn = Button(this).apply {
            text = "Clear"
            textSize = 11f
            setOnClickListener {
                activityLog.clear()
                renderActivityLog()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "Activity Log (Allowed Traffic)"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = roundedRect("#111827", "#374151", 10, 1)
            visibility = if (prefs.logsEnabled) View.VISIBLE else View.GONE
            addView(header, matchWrap(bottomDp = 4))
            addView(logEntriesContainer, matchWrap())
            renderActivityLog()
        }
    }

    private fun buildManualPackageSection(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply {
            text = "Manual Package Target (system/non-launcher tests)"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }, matchWrap(bottomDp = 4))

        manualPackageEntry = EditText(this).apply {
            hint = "e.g. com.android.chrome"
            textSize = 13f
            isSingleLine = true
        }
        val addBtn = Button(this).apply {
            text = "Add"
            setOnClickListener {
                val pkg = manualPackageEntry.text.toString().trim()
                if (pkg.isNotEmpty()) {
                    globalSelected.add(pkg)
                    wifiSelected.add(pkg)
                    mobileSelected.add(pkg)
                    persistSelections()
                    hasUnappliedChanges = true
                    manualPackageEntry.setText("")
                    addAppRow(AppEntry("[Manual] $pkg", pkg, -1), insertAtTop = true)
                    refreshStatus()
                }
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(manualPackageEntry, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(addBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        box.addView(row, matchWrap())
        return box
    }

    private fun applyConfiguredModes() {
        val policy = prefs.defaultPolicy
        val mode = prefs.networkMode

        val policyText = if (policy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC) {
            "Block all & allow specific"
        } else {
            "Allow all & block specific"
        }
        val modeText = if (mode == NetworkMode.PER_NETWORK) {
            "Per Wi-Fi / Mobile (more battery use)"
        } else {
            "Global (Wi-Fi + Mobile)"
        }
        modeSummaryLabel.text = "Policy: $policyText  |  Mode: $modeText"

        listHeadingLabel.text = when {
            policy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC && mode == NetworkMode.GLOBAL ->
                "Check apps to ALLOW internet access (all others blocked):"
            policy == DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC && mode == NetworkMode.GLOBAL ->
                "Check apps to BLOCK internet access (all others allowed):"
            policy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC && mode == NetworkMode.PER_NETWORK ->
                "Check Wi-Fi / Mobile boxes to ALLOW per network (unchecked = blocked):"
            else ->
                "Check Wi-Fi / Mobile boxes to BLOCK per network (unchecked = allowed):"
        }

        hasUnappliedChanges = true
        loadAndRenderApps()
        refreshStatus()
    }

    private fun onToggleFirewallClicked() {
        if (latestSnapshot.isRunning) {
            showTransitionState("â— STOPPING...", "Stopping local blackhole VPN...")
            val stopIntent = Intent(this, NetByAppVpnService::class.java).apply {
                action = NetByAppVpnService.ACTION_STOP
            }
            startService(stopIntent)
            latestSnapshot = latestSnapshot.copy(isRunning = false, statusMessage = "Stopped by user")
            uiHandler.postDelayed({
                isTransitioning = false
                refreshStatus()
            }, 350L)
        } else {
            startOrApplyRules("â— STARTING...", "Requesting VPN permission & starting...")
        }
    }

    private fun startOrApplyRules(pillText: String, detailText: String) {
        val policy = prefs.defaultPolicy
        val mode = prefs.networkMode

        if (policy == DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC && mode == NetworkMode.GLOBAL && globalSelected.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No Apps Selected")
                .setMessage("In 'Allow all & block specific' mode, check at least one app to block before starting.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        showTransitionState(pillText, detailText)
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(prepareIntent, REQ_VPN_CONSENT)
        } else {
            launchVpnService()
        }
    }

    private fun launchVpnService() {
        persistSelections()
        val intent = Intent(this, NetByAppVpnService::class.java).apply {
            action = NetByAppVpnService.ACTION_START_OR_UPDATE
            putExtra(NetByAppVpnService.EXTRA_POLICY, prefs.defaultPolicy.code)
            putExtra(NetByAppVpnService.EXTRA_MODE, prefs.networkMode.code)
            putExtra(NetByAppVpnService.EXTRA_GLOBAL_PKGS, globalSelected.toTypedArray())
            putExtra(NetByAppVpnService.EXTRA_WIFI_PKGS, wifiSelected.toTypedArray())
            putExtra(NetByAppVpnService.EXTRA_MOBILE_PKGS, mobileSelected.toTypedArray())
        }
        hasUnappliedChanges = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        uiHandler.postDelayed({
            isTransitioning = false
            requestVpnStatus()
            refreshStatus()
        }, 450L)
    }

    private fun refreshStatus() {
        val snap = latestSnapshot
        statsLabel.text = "Dropped: ${"%,d".format(snap.droppedPackets)} packets (${formatBytes(snap.droppedBytes)})"
        if (isTransitioning) return

        if (snap.isRunning) {
            statePill.text = "â— RUNNING"
            statePill.background = roundedRect("#2E7D32", null, 14)
            statusCard.background = roundedRect("#ECFDF3", "#81C784", 12, 2)
            statusDetailLabel.text = snap.statusMessage
            statusDetailLabel.setTextColor(Color.parseColor("#1B5E20"))

            toggleFirewallButton.text = "Stop Firewall"
            toggleFirewallButton.background = roundedRect("#C62828", null, 8)
            toggleFirewallButton.isEnabled = true

            applyRulesButton.isEnabled = true
            applyRulesButton.text = if (hasUnappliedChanges) "Apply Changes *" else "Apply Changes"
            applyRulesButton.background = roundedRect(if (hasUnappliedChanges) "#1565C0" else "#546E7A", null, 8)
            applyRulesButton.setTextColor(Color.WHITE)
        } else {
            statePill.text = "â— STOPPED"
            statePill.background = roundedRect("#C62828", null, 14)
            statusCard.background = roundedRect("#FEF2F2", "#EF9A9A", 12, 2)
            statusDetailLabel.text = snap.statusMessage
            statusDetailLabel.setTextColor(Color.parseColor("#7F1D1D"))

            toggleFirewallButton.text = "Start Firewall"
            toggleFirewallButton.background = roundedRect("#2E7D32", null, 8)
            toggleFirewallButton.isEnabled = true

            applyRulesButton.isEnabled = false
            applyRulesButton.text = "Apply Changes"
            applyRulesButton.background = roundedRect("#E2E8F0", null, 8)
            applyRulesButton.setTextColor(Color.parseColor("#64748B"))
        }
    }

    private fun showTransitionState(pillText: String, detailText: String) {
        isTransitioning = true
        statePill.text = pillText
        statePill.background = roundedRect("#EF6C00", null, 14)
        statusCard.background = roundedRect("#FFF8E1", "#FFB74D", 12, 2)
        statusDetailLabel.text = detailText
        statusDetailLabel.setTextColor(Color.parseColor("#E65100"))
        toggleFirewallButton.isEnabled = false
        applyRulesButton.isEnabled = false
    }

    // --- Monitoring & Battery Safeguards ---
    private fun onMonitoringToggled(enabled: Boolean) {
        if (suppressMonitoringToggle) return
        if (!enabled) {
            disableMonitoring("Monitoring turned off by user. Last captured stats remain visible.")
            return
        }

        val violation = checkBatterySafeguardViolation()
        if (violation != null) {
            setMonitoringSwitchSilently(false)
            monitoringStatusLabel.text = "Blocked by safeguard: $violation"
            monitoringStatusLabel.setTextColor(Color.parseColor("#B91C1C"))
            AlertDialog.Builder(this)
                .setTitle("Battery Safeguard Active")
                .setMessage(violation)
                .setPositiveButton("OK", null)
                .show()
            return
        }

        if (!trafficMonitor.hasUsageAccessPermission()) {
            setMonitoringSwitchSilently(false)
            AlertDialog.Builder(this)
                .setTitle("Usage Access Needed")
                .setMessage("To inspect allowed apps' bytes & packets without routing them through the VPN, enable 'Usage access' for NetByApp in Android Settings.")
                .setPositiveButton("Open Settings") { _, _ -> trafficMonitor.openUsageAccessSettings() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val now = System.currentTimeMillis()
        monitoringActive = true
        monitoringExpiresAtMs = now + prefs.autoOffMinutes * 60_000L
        sampleNowButton.isEnabled = true

        val baseline = trafficMonitor.queryAllUidStats(now - 86_400_000L, now)
        sessionBaselineStats = baseline
        previousSampleStats = baseline
        last24hStats = baseline
        sessionDeltaStats.clear()
        lastSampleMs = now

        monitoringStatusLabel.setTextColor(Color.parseColor("#1B5E20"))
        updateMonitoringCountdownLabel()
        updateAllVisibleUidLabels()
    }

    private fun disableMonitoring(reason: String) {
        monitoringActive = false
        sampleNowButton.isEnabled = false
        setMonitoringSwitchSilently(false)
        monitoringStatusLabel.text = reason
        monitoringStatusLabel.setTextColor(Color.parseColor("#64748B"))
    }

    private fun tickMonitoringSafeguards() {
        if (!monitoringActive) return
        val now = System.currentTimeMillis()
        if (now >= monitoringExpiresAtMs) {
            disableMonitoring("Auto-stopped after ${prefs.autoOffMinutes} min timer safeguard.")
            return
        }
        val violation = checkBatterySafeguardViolation()
        if (violation != null) {
            disableMonitoring("Auto-stopped: $violation")
            return
        }
        updateMonitoringCountdownLabel()
        if (now - lastSampleMs >= SAMPLE_INTERVAL_MS) {
            sampleTrafficStats(force = false)
        }
    }

    private fun sampleTrafficStats(force: Boolean) {
        if (!monitoringActive && !force) return
        val now = System.currentTimeMillis()
        val current = trafficMonitor.queryAllUidStats(now - 86_400_000L, now)
        last24hStats = current
        lastSampleMs = now

        val appByUid = cachedApps.filter { it.uid >= 0 }.associateBy { it.uid }
        var logUpdated = false

        for ((uid, stats) in current) {
            val base = sessionBaselineStats[uid] ?: AppTrafficStats(uid)
            sessionDeltaStats[uid] = stats.subtract(base)

            if (prefs.logsEnabled) {
                val app = appByUid[uid] ?: continue
                val prev = previousSampleStats[uid] ?: stats
                val step = stats.subtract(prev)
                if (step.totalBytes > 0 || step.totalPackets > 0) {
                    val wifiBytes = step.wifiRxBytes + step.wifiTxBytes
                    val mobBytes = step.mobileRxBytes + step.mobileTxBytes
                    val transport = if (wifiBytes >= mobBytes) "Wi-Fi" else "Mobile"
                    activityLog.add(0, TrafficLogEntry(now, app.appName, app.packageName, step.totalPackets, step.totalBytes, transport))
                    if (activityLog.size > MAX_LOG_ENTRIES) activityLog.removeAt(activityLog.lastIndex)
                    logUpdated = true
                }
            }
        }
        previousSampleStats = current

        if (sortByUsage) renderAppList() else updateAllVisibleUidLabels()
        if (logUpdated) renderActivityLog()
    }

    private fun checkBatterySafeguardViolation(): String? {
        val powerMgr = getSystemService(POWER_SERVICE) as? PowerManager
        if (powerMgr?.isPowerSaveMode == true) {
            return "Android Battery Saver is enabled."
        }
        val battIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battIntent != null) {
            val level = battIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val status = battIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                if (pct <= LOW_BATTERY_CUTOFF_PCT && !charging) {
                    return "Battery is low ($pct% and unplugged)."
                }
            }
        }
        return null
    }

    private fun updateMonitoringCountdownLabel() {
        val remSec = ((monitoringExpiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)) / 1000L
        monitoringStatusLabel.text =
            "â— Monitoring ACTIVE â€¢ Auto-off in ${remSec / 60}m ${"%02d".format(remSec % 60)}s (or â‰¤20% / Battery Saver)"
    }

    private fun setMonitoringSwitchSilently(checked: Boolean) {
        suppressMonitoringToggle = true
        monitoringSwitch.isChecked = checked
        suppressMonitoringToggle = false
    }

    private fun renderActivityLog() {
        logEntriesContainer.removeAllViews()
        if (activityLog.isEmpty()) {
            logEntriesContainer.addView(TextView(this).apply {
                text = "No traffic spikes recorded yet. Enable Usage Monitor above to capture allowed-app bursts."
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#9CA3AF"))
            })
            return
        }
        for (entry in activityLog.take(20)) {
            val ts = timeFormat.format(Date(entry.timestampMs))
            logEntriesContainer.addView(TextView(this).apply {
                text = "[$ts] ${entry.appName} (${entry.transport}) +${formatBytes(entry.deltaBytes)} / +${entry.deltaPackets} pkts"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#A7F3D0"))
                setPadding(0, dp(2), 0, dp(2))
            })
        }
    }

    // --- App Enumeration & Rendering ---
    private fun loadAndRenderApps() {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(launcherIntent, 0)
        }

        val map = LinkedHashMap<String, AppEntry>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == packageName || map.containsKey(pkg)) continue
            val label = info.loadLabel(packageManager)?.toString() ?: pkg
            val uid = info.activityInfo?.applicationInfo?.uid ?: -1
            map[pkg] = AppEntry(label, pkg, uid)
        }
        cachedApps = map.values.sortedBy { it.appName.lowercase(Locale.US) }
        renderAppList()
    }

    private fun renderAppList() {
        appListContainer.removeAllViews()
        uidStatsLabels.clear()

        val ordered = if (sortByUsage) {
            cachedApps.sortedWith(
                compareByDescending<AppEntry> { last24hStats[it.uid]?.totalBytes ?: 0L }
                    .thenBy { it.appName.lowercase(Locale.US) }
            )
        } else {
            cachedApps
        }

        for (app in ordered) {
            addAppRow(app, insertAtTop = false)
        }
    }

    private fun addAppRow(app: AppEntry, insertAtTop: Boolean) {
        val mode = prefs.networkMode
        val uidSuffix = if (app.uid >= 0) " (UID ${app.uid})" else ""

        val usageLabel = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#0F766E"))
            visibility = View.GONE
        }
        if (app.uid >= 0) {
            uidStatsLabels[app.uid] = usageLabel
            applyUsageLabel(app.uid, usageLabel)
        }

        val textStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = app.appName
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            })
            addView(TextView(this@MainActivity).apply {
                text = "${app.packageName}$uidSuffix"
                textSize = 11f
                setTextColor(Color.parseColor("#64748B"))
            })
            addView(usageLabel)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }

        if (mode == NetworkMode.GLOBAL) {
            val cb = CheckBox(this).apply {
                isChecked = globalSelected.contains(app.packageName)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) globalSelected.add(app.packageName) else globalSelected.remove(app.packageName)
                    onRulesModified()
                }
            }
            row.addView(cb)
            row.addView(textStack, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            val wifiCb = CheckBox(this).apply {
                isChecked = wifiSelected.contains(app.packageName)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) wifiSelected.add(app.packageName) else wifiSelected.remove(app.packageName)
                    onRulesModified()
                }
            }
            val mobCb = CheckBox(this).apply {
                isChecked = mobileSelected.contains(app.packageName)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) mobileSelected.add(app.packageName) else mobileSelected.remove(app.packageName)
                    onRulesModified()
                }
            }
            row.addView(textStack, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(labeledCheck("Wi-Fi", wifiCb))
            row.addView(labeledCheck("Mobile", mobCb))
        }

        if (insertAtTop) appListContainer.addView(row, 0) else appListContainer.addView(row)
    }

    private fun labeledCheck(label: String, cb: CheckBox): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 10f
                setTextColor(Color.parseColor("#64748B"))
            })
            addView(cb)
        }

    private fun onRulesModified() {
        persistSelections()
        hasUnappliedChanges = true
        refreshStatus()
    }

    private fun persistSelections() {
        prefs.setGlobalPackages(globalSelected)
        prefs.setWifiPackages(wifiSelected)
        prefs.setMobilePackages(mobileSelected)
    }

    private fun updateAllVisibleUidLabels() {
        for ((uid, label) in uidStatsLabels) applyUsageLabel(uid, label)
    }

    private fun applyUsageLabel(uid: Int, label: TextView) {
        val day = last24hStats[uid]
        val delta = sessionDeltaStats[uid]
        val has24h = day != null && (day.totalBytes > 0 || day.totalPackets > 0)
        val hasDelta = delta != null && (delta.totalBytes > 0 || delta.totalPackets > 0)
        if (!has24h && !hasDelta) {
            label.visibility = View.GONE
            return
        }
        var txt = if (has24h) "24h: ${formatBytes(day!!.totalBytes)} (${"%,d".format(day.totalPackets)} pkts)" else "24h: 0 B"
        if (hasDelta) {
            txt += "  |  Session: +${formatBytes(delta!!.totalBytes)} (+${"%,d".format(delta.totalPackets)})"
        }
        label.text = txt
        label.visibility = View.VISIBLE
    }

    private fun applySystemBarInsets(view: View, basePadPx: Int) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(basePadPx + bars.left, basePadPx + bars.top, basePadPx + bars.right, basePadPx + bars.bottom)
            }
            insets
        }
    }

    private fun roundedRect(fillHex: String, strokeHex: String?, radiusDp: Int, strokeWidthDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
        }

    private fun matchWrap(bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(bottomDp) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
