package uk.co.dbak91.netbyapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log

/**
 * Silently restarts NetByAppVpnService after device reboot (post-unlock BOOT_COMPLETED only â€”
 * intentionally NOT DirectBootAware so Credential Encrypted SharedPreferences never crash).
 */
class BootPersistenceReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "NetByAppBoot"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null) return
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val prefs = FirewallPrefs(context)
        if (!prefs.bootPersistenceEnabled || !prefs.firewallArmed) {
            return
        }

        // VpnService.prepare() returns null only when VPN consent is already granted.
        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "Skipping boot auto-start: VPN consent is not currently granted.")
            return
        }

        val startIntent = Intent(context, NetByAppVpnService::class.java).apply {
            this.action = NetByAppVpnService.ACTION_BOOT_START
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(startIntent)
            } else {
                context.startService(startIntent)
            }
            Log.i(TAG, "Silently restarted NetByAppVpnService after boot.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restart NetByAppVpnService after boot: ${e.message}", e)
        }
    }
}
