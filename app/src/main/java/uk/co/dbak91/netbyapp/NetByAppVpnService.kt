package uk.co.dbak91.netbyapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class FirewallSnapshot(
    val isRunning: Boolean,
    val statusMessage: String,
    val activeTransport: String,
    val droppedPackets: Long,
    val droppedBytes: Long
)

/**
 * Runs in dedicated :vpn process (android:process=":vpn", android:stopWithTask="false")
 * so swiping the UI from Recents frees 100% of UI/Skia/GL RAM while keeping this firewall alive.
 */
class NetByAppVpnService : VpnService() {

    companion object {
        private const val TAG = "NetByAppVpn"
        private const val CHANNEL_ID = "netbyapp_firewall"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START_OR_UPDATE = "uk.co.dbak91.netbyapp.ACTION_START_OR_UPDATE"
        const val ACTION_BOOT_START = "uk.co.dbak91.netbyapp.ACTION_BOOT_START"
        const val ACTION_STOP = "uk.co.dbak91.netbyapp.ACTION_STOP"
        const val ACTION_REQUEST_STATUS = "uk.co.dbak91.netbyapp.ACTION_REQUEST_STATUS"
        const val ACTION_STATUS_BROADCAST = "uk.co.dbak91.netbyapp.ACTION_STATUS_BROADCAST"

        const val EXTRA_POLICY = "extra_policy"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_GLOBAL_PKGS = "extra_global_pkgs"
        const val EXTRA_WIFI_PKGS = "extra_wifi_pkgs"
        const val EXTRA_MOBILE_PKGS = "extra_mobile_pkgs"

        const val EXTRA_IS_RUNNING = "extra_is_running"
        const val EXTRA_STATUS_MSG = "extra_status_msg"
        const val EXTRA_TRANSPORT = "extra_transport"
        const val EXTRA_DROPPED_PKTS = "extra_dropped_pkts"
        const val EXTRA_DROPPED_BYTES = "extra_dropped_bytes"
    }

    private val tunnelLock = Any()
    private val stateLock = Any()
    private var isRunningState = false
    private var statusMessageState = "Firewall is inactive"
    private var activeTransportState = "Global"
    private val droppedPackets = AtomicLong(0L)
    private val droppedBytes = AtomicLong(0L)

    private var tunInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private val drainStopFlag = AtomicBoolean(false)

    private var policy = DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC
    private var mode = NetworkMode.GLOBAL
    private var globalPackages: Array<String> = emptyArray()
    private var wifiPackages: Array<String> = emptyArray()
    private var mobilePackages: Array<String> = emptyArray()

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var currentTransport = "Global (Wi-Fi + Mobile)"

    private val statusQueryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_REQUEST_STATUS) {
                broadcastCurrentState()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(ACTION_REQUEST_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusQueryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statusQueryReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            FirewallPrefs(this).firewallArmed = false
            unregisterNetworkMonitor()
            tearDownTunnel("Stopped by user")
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        // Load saved rules from disk on sticky restart, silent boot restart, or Android Always-on VPN start.
        if (intent == null || action == ACTION_BOOT_START || action == SERVICE_INTERFACE) {
            val prefs = FirewallPrefs(this)
            policy = prefs.defaultPolicy
            mode = prefs.networkMode
            globalPackages = prefs.getGlobalPackages().toTypedArray()
            wifiPackages = prefs.getWifiPackages().toTypedArray()
            mobilePackages = prefs.getMobilePackages().toTypedArray()
        } else {
            policy = DefaultPolicy.fromCode(intent.getIntExtra(EXTRA_POLICY, DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC.code))
            mode = NetworkMode.fromCode(intent.getIntExtra(EXTRA_MODE, NetworkMode.GLOBAL.code))
            globalPackages = intent.getStringArrayExtra(EXTRA_GLOBAL_PKGS) ?: emptyArray()
            wifiPackages = intent.getStringArrayExtra(EXTRA_WIFI_PKGS) ?: emptyArray()
            mobilePackages = intent.getStringArrayExtra(EXTRA_MOBILE_PKGS) ?: emptyArray()
        }

        if (mode == NetworkMode.PER_NETWORK) {
            registerNetworkMonitor()
            currentTransport = detectPhysicalTransport()
        } else {
            unregisterNetworkMonitor()
            currentTransport = "Global (Wi-Fi + Mobile)"
        }

        FirewallPrefs(this).firewallArmed = true
        startForegroundCompat()
        applyActiveRules()
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked or superseded by another VPN.")
        FirewallPrefs(this).firewallArmed = false
        unregisterNetworkMonitor()
        tearDownTunnel("Revoked by system or another VPN")
        stopForegroundCompat()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(statusQueryReceiver)
        } catch (_: Exception) {
        }
        unregisterNetworkMonitor()
        tearDownTunnel("Service destroyed")
        super.onDestroy()
    }

    private fun onPhysicalNetworkChanged() {
        if (mode != NetworkMode.PER_NETWORK) return
        val newTransport = detectPhysicalTransport()
        if (newTransport == currentTransport) return
        Log.i(TAG, "Physical transport changed: $currentTransport -> $newTransport")
        currentTransport = newTransport
        startForegroundCompat()
        applyActiveRules()
    }

    private fun applyActiveRules() {
        synchronized(tunnelLock) {
            tearDownTunnelLocked("Rebuilding tunnel...")

            val ownPkg = packageName
            val selected = resolvePackagesForTransport()
                .asSequence()
                .filter { it.isNotBlank() && it != ownPkg }
                .distinct()
                .toList()

            // CRITICAL FOOTGUN GUARD:
            // Establishing a VPN with 0 addAllowedApplication() calls routes ALL apps into the blackhole!
            if (policy == DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC && selected.isEmpty()) {
                val msg = if (mode == NetworkMode.PER_NETWORK) {
                    "Active (monitoring $currentTransport â€” 0 apps blocked on this network)"
                } else {
                    "Inactive (select at least one app to block)"
                }
                updateState(mode == NetworkMode.PER_NETWORK, msg, currentTransport)
                if (mode == NetworkMode.GLOBAL) {
                    stopForegroundCompat()
                    stopSelf()
                }
                return
            }

            val builder = Builder()
                .setSession("NetByApp Local Firewall")
                .setBlocking(true) // Blocking read() sleeps in Linux kernel = 0% idle CPU
                // IPv4 blackhole
                .addAddress("10.215.0.1", 32)
                .addRoute("0.0.0.0", 0)
                // IPv6 blackhole (prevents IPv6 bypass on dual-stack networks)
                .addAddress("fd00:215::1", 128)
                .addRoute("::", 0)
                // Sink DNS queries into TUN instead of leaking via netd
                .addDnsServer("10.215.0.2")
                .addDnsServer("fd00:215::2")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            val applied = ArrayList<String>(selected.size)
            if (policy == DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC) {
                for (pkg in selected) {
                    try {
                        builder.addAllowedApplication(pkg)
                        applied.add(pkg)
                    } catch (_: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Package not found, skipping: $pkg")
                    }
                }
                if (applied.isEmpty()) {
                    updateState(false, "No valid packages found to block", currentTransport)
                    stopForegroundCompat()
                    stopSelf()
                    return
                }
            } else {
                // Block-all (whitelist) mode: exclude NetByApp itself + allowed apps.
                try {
                    builder.addDisallowedApplication(ownPkg)
                } catch (_: PackageManager.NameNotFoundException) {
                }
                for (pkg in selected) {
                    try {
                        builder.addDisallowedApplication(pkg)
                        applied.add(pkg)
                    } catch (_: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Package not found, skipping: $pkg")
                    }
                }
            }

            val tun = try {
                builder.establish()
            } catch (e: Exception) {
                Log.e(TAG, "Establish failed", e)
                updateState(false, "Establish failed: ${e.message}", currentTransport)
                stopForegroundCompat()
                stopSelf()
                return
            }

            if (tun == null) {
                updateState(false, "Establish returned null (VPN consent missing?)", currentTransport)
                stopForegroundCompat()
                stopSelf()
                return
            }

            tunInterface = tun
            drainStopFlag.set(false)

            val thread = Thread({ drainPacketsLoop(tun) }, "NetByApp-TunDrain").apply {
                isDaemon = true
                start()
            }
            drainThread = thread

            val summary = if (policy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC) {
                "Active ($currentTransport) â€” blocking ALL except ${applied.size} allowed app(s)"
            } else {
                "Active ($currentTransport) â€” blocking ${applied.size} app(s)"
            }
            updateState(true, summary, currentTransport)
            Log.i(TAG, summary)
        }
    }

    private fun drainPacketsLoop(tun: ParcelFileDescriptor) {
        // Single reused buffer: zero per-packet heap allocations.
        val buffer = ByteArray(32768)
        try {
            FileInputStream(tun.fileDescriptor).use { input ->
                while (!drainStopFlag.get()) {
                    val read = input.read(buffer)
                    if (read > 0) {
                        droppedPackets.incrementAndGet()
                        droppedBytes.addAndGet(read.toLong())
                    } else if (read < 0) {
                        break
                    }
                }
            }
        } catch (_: IOException) {
            // Expected when tun.close() interrupts the blocking kernel read().
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error in drain loop", e)
        }
    }

    private fun resolvePackagesForTransport(): Array<String> = when (mode) {
        NetworkMode.GLOBAL -> globalPackages
        NetworkMode.PER_NETWORK -> when (currentTransport) {
            "Wi-Fi" -> wifiPackages
            else -> mobilePackages
        }
    }

    private fun registerNetworkMonitor() {
        if (networkCallback != null) return
        val cm = connectivityManager ?: (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
            .also { connectivityManager = it } ?: return

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onPhysicalNetworkChanged()
            override fun onLost(network: Network) = onPhysicalNetworkChanged()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onPhysicalNetworkChanged()
        }
        networkCallback = cb
        cm.registerNetworkCallback(request, cb)
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
    }

    @Suppress("DEPRECATION")
    private fun detectPhysicalTransport(): String {
        val cm = connectivityManager ?: (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
            .also { connectivityManager = it } ?: return "Unknown"

        var hasWifi = false
        var hasCellular = false
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) hasWifi = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) hasCellular = true
        }
        return when {
            hasWifi -> "Wi-Fi"
            hasCellular -> "Mobile"
            else -> "Offline"
        }
    }

    private fun tearDownTunnel(reason: String) = synchronized(tunnelLock) {
        tearDownTunnelLocked(reason)
    }

    private fun tearDownTunnelLocked(reason: String) {
        drainStopFlag.set(true)
        try {
            tunInterface?.close()
        } catch (_: Exception) {
        } finally {
            tunInterface = null
        }
        try {
            drainThread?.join(500)
        } catch (_: InterruptedException) {
        }
        drainThread = null
        updateState(false, reason, currentTransport)
    }

    private fun startForegroundCompat() {
        ensureNotificationChannel()
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val modeLabel = if (policy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC) "Block-all" else "Allow-all"
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        // Note: Because POST_NOTIFICATIONS is NOT requested on Android 13+,
        // startForeground() keeps full FGS survival priority while Android suppresses the shade notification.
        val notification = builder
            .setContentTitle("NetByApp Firewall Active")
            .setContentText("$modeLabel â€¢ $currentTransport")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NetByApp Firewall",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Silent foreground channel for NetByApp firewall."
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun updateState(running: Boolean, message: String, transport: String) {
        synchronized(stateLock) {
            isRunningState = running
            statusMessageState = message
            activeTransportState = transport
        }
        broadcastCurrentState()
    }

    private fun broadcastCurrentState() {
        val snap = synchronized(stateLock) {
            FirewallSnapshot(
                isRunning = isRunningState,
                statusMessage = statusMessageState,
                activeTransport = activeTransportState,
                droppedPackets = droppedPackets.get(),
                droppedBytes = droppedBytes.get()
            )
        }
        val intent = Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_IS_RUNNING, snap.isRunning)
            putExtra(EXTRA_STATUS_MSG, snap.statusMessage)
            putExtra(EXTRA_TRANSPORT, snap.activeTransport)
            putExtra(EXTRA_DROPPED_PKTS, snap.droppedPackets)
            putExtra(EXTRA_DROPPED_BYTES, snap.droppedBytes)
        }
        sendBroadcast(intent)
    }
}
