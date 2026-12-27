package uk.co.dbak91.netbyapp

import android.content.Context
import android.content.SharedPreferences

enum class DefaultPolicy(val code: Int) {
    ALLOW_ALL_BLOCK_SPECIFIC(0),
    BLOCK_ALL_ALLOW_SPECIFIC(1);

    companion object {
        fun fromCode(code: Int): DefaultPolicy =
            entries.firstOrNull { it.code == code } ?: ALLOW_ALL_BLOCK_SPECIFIC
    }
}

enum class NetworkMode(val code: Int) {
    GLOBAL(0),
    PER_NETWORK(1);

    companion object {
        fun fromCode(code: Int): NetworkMode =
            entries.firstOrNull { it.code == code } ?: GLOBAL
    }
}

class FirewallPrefs(context: Context) {
    // Written exclusively by UI process; read by :vpn after boot/restart (zero cross-process write races).
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("netbyapp_prefs", Context.MODE_PRIVATE)

    // Written exclusively by :vpn process (NetByAppVpnService / BootPersistenceReceiver).
    private val vpnStatePrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("netbyapp_vpn_state", Context.MODE_PRIVATE)

    var isOnboardingComplete: Boolean
        get() = prefs.getBoolean("onboarding_complete", false)
        set(value) = prefs.edit().putBoolean("onboarding_complete", value).apply()

    var defaultPolicy: DefaultPolicy
        get() = DefaultPolicy.fromCode(prefs.getInt("default_policy", DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC.code))
        set(value) = prefs.edit().putInt("default_policy", value.code).apply()

    var networkMode: NetworkMode
        get() = NetworkMode.fromCode(prefs.getInt("network_mode", NetworkMode.GLOBAL.code))
        set(value) = prefs.edit().putInt("network_mode", value.code).apply()

    var autoOffMinutes: Int
        get() = prefs.getInt("monitoring_auto_off_minutes", 30)
        set(value) = prefs.edit().putInt("monitoring_auto_off_minutes", value.coerceIn(5, 120)).apply()

    var logsEnabled: Boolean
        get() = prefs.getBoolean("monitoring_logs_enabled", false)
        set(value) = prefs.edit().putBoolean("monitoring_logs_enabled", value).apply()

    var bootPersistenceEnabled: Boolean
        get() = prefs.getBoolean("boot_persistence_enabled", true)
        set(value) { prefs.edit().putBoolean("boot_persistence_enabled", value).commit() }

    /**
     * Tracks whether the user intentionally left the firewall running so reboot auto-start
     * only resumes if it was active prior to reboot. Stored in dedicated :vpn-owned file.
     */
    var firewallArmed: Boolean
        get() = vpnStatePrefs.getBoolean("firewall_armed", false)
        set(value) { vpnStatePrefs.edit().putBoolean("firewall_armed", value).commit() }

    fun getGlobalPackages(): MutableSet<String> =
        HashSet(prefs.getStringSet("global_packages", emptySet()) ?: emptySet())

    fun setGlobalPackages(packages: Set<String>) {
        prefs.edit().putStringSet("global_packages", HashSet(packages)).apply()
    }

    fun getWifiPackages(): MutableSet<String> =
        HashSet(prefs.getStringSet("wifi_packages", emptySet()) ?: emptySet())

    fun setWifiPackages(packages: Set<String>) {
        prefs.edit().putStringSet("wifi_packages", HashSet(packages)).apply()
    }

    fun getMobilePackages(): MutableSet<String> =
        HashSet(prefs.getStringSet("mobile_packages", emptySet()) ?: emptySet())

    fun setMobilePackages(packages: Set<String>) {
        prefs.edit().putStringSet("mobile_packages", HashSet(packages)).apply()
    }
}
