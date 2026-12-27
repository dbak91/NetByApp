package uk.co.dbak91.netbyapp

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log

data class AppTrafficStats(
    val uid: Int,
    val wifiRxBytes: Long = 0L,
    val wifiTxBytes: Long = 0L,
    val wifiPackets: Long = 0L,
    val mobileRxBytes: Long = 0L,
    val mobileTxBytes: Long = 0L,
    val mobilePackets: Long = 0L
) {
    val totalBytes: Long get() = wifiRxBytes + wifiTxBytes + mobileRxBytes + mobileTxBytes
    val totalPackets: Long get() = wifiPackets + mobilePackets

    fun subtract(base: AppTrafficStats): AppTrafficStats = AppTrafficStats(
        uid = uid,
        wifiRxBytes = (wifiRxBytes - base.wifiRxBytes).coerceAtLeast(0L),
        wifiTxBytes = (wifiTxBytes - base.wifiTxBytes).coerceAtLeast(0L),
        wifiPackets = (wifiPackets - base.wifiPackets).coerceAtLeast(0L),
        mobileRxBytes = (mobileRxBytes - base.mobileRxBytes).coerceAtLeast(0L),
        mobileTxBytes = (mobileTxBytes - base.mobileTxBytes).coerceAtLeast(0L),
        mobilePackets = (mobilePackets - base.mobilePackets).coerceAtLeast(0L)
    )
}

data class TrafficLogEntry(
    val timestampMs: Long,
    val appName: String,
    val packageName: String,
    val deltaPackets: Long,
    val deltaBytes: Long,
    val transport: String
)

class TrafficMonitor(private val context: Context) {

    companion object {
        private const val TAG = "NetByAppStats"
    }

    @Suppress("DEPRECATION")
    fun hasUsageAccessPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun openUsageAccessSettings() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /**
     * Queries exact per-UID bytes and packets from Android's kernel NetworkStatsManager
     * in just 2 IPC calls (Wi-Fi + Mobile) â€” zero VPN proxying of allowed apps.
     */
    @Suppress("DEPRECATION")
    fun queryAllUidStats(startMs: Long, endMs: Long): Map<Int, AppTrafficStats> {
        if (!hasUsageAccessPermission()) return emptyMap()
        val mgr = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
            ?: return emptyMap()

        val acc = HashMap<Int, MutableStats>()
        queryTransport(mgr, ConnectivityManager.TYPE_WIFI, isWifi = true, startMs, endMs, acc)
        queryTransport(mgr, ConnectivityManager.TYPE_MOBILE, isWifi = false, startMs, endMs, acc)

        return acc.mapValues { (uid, s) ->
            AppTrafficStats(
                uid = uid,
                wifiRxBytes = s.wifiRx,
                wifiTxBytes = s.wifiTx,
                wifiPackets = s.wifiPkts,
                mobileRxBytes = s.mobileRx,
                mobileTxBytes = s.mobileTx,
                mobilePackets = s.mobilePkts
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun queryTransport(
        mgr: NetworkStatsManager,
        type: Int,
        isWifi: Boolean,
        startMs: Long,
        endMs: Long,
        acc: MutableMap<Int, MutableStats>
    ) {
        try {
            val stats = mgr.querySummary(type, null, startMs, endMs) ?: return
            stats.use {
                val bucket = NetworkStats.Bucket()
                while (it.hasNextBucket() && it.getNextBucket(bucket)) {
                    val uid = bucket.uid
                    if (uid < 0) continue
                    val entry = acc.getOrPut(uid) { MutableStats() }
                    if (isWifi) {
                        entry.wifiRx += bucket.rxBytes
                        entry.wifiTx += bucket.txBytes
                        entry.wifiPkts += bucket.rxPackets + bucket.txPackets
                    } else {
                        entry.mobileRx += bucket.rxBytes
                        entry.mobileTx += bucket.txBytes
                        entry.mobilePkts += bucket.rxPackets + bucket.txPackets
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying stats for type=$type: ${e.message}")
        }
    }

    private class MutableStats {
        var wifiRx = 0L
        var wifiTx = 0L
        var wifiPkts = 0L
        var mobileRx = 0L
        var mobileTx = 0L
        var mobilePkts = 0L
    }
}
