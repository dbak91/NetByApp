# Technical Feasibility Review: NetByApp (Android Per-App Internet Firewall)

> **Status:** Phase 0 Feasibility Review + Minimal PoC Scaffold  
> **Target Hardware:** Google Pixel 8a (stock Android, unrooted)  
> **Current Dev Environment:** Windows, .NET 10 SDK (`10.0.402`), `.NET MAUI` Android workload (`36.1.118`), Android SDK `android-36`, OpenJDK `21.0.13`

---

## 1. Executive Verdict

**Feasible? Yes — with important caveats you must validate on hardware before committing to the full UI.**

A local blackhole firewall built on Android's public `android.net.VpnService` API **can** reliably block internet access for selected user-installed applications without root, without a remote server, and without packet inspection. This is the same foundational mechanism used by well-known non-root Android firewalls (such as NetGuard and RethinkDNS in sinkhole mode).

However, **several assumptions in the initial handover need to be challenged early**:

1. **One-VPN-per-user ceiling:** Android only allows **one** active `VpnService` per user profile. While NetByApp is active, the user **cannot** simultaneously run a commercial VPN (WireGuard, NordVPN, Tailscale, corporate VPN). This is an OS-level limitation, not a bug you can work around.
2. **`.NET MAUI` vs. Kotlin/Native RAM & battery footprint (critical trade-off):** Using your `AndroidHelloWorld` (`.NET 10 MAUI`) template is **excellent for this PoC** because you skip learning Gradle/Kotlin boilerplate and can test `VpnService` on your Pixel 8a today. **However**, a `VpnService` stays resident in memory 24/7 as a foreground service. A .NET MAUI process hosts the Mono/.NET runtime + MAUI assemblies (~45–80 MB PSS idle), whereas a lean Kotlin-only process with no heavy UI framework in the service process (or a separate `:vpn` process) can sit around ~15–25 MB PSS. **Action:** Benchmark RAM/battery of the .NET MAUI PoC on the Pixel 8a in Step 7 before deciding whether to stay in .NET MAUI or move the production app (or a `:vpn` service process) to Kotlin.
3. **Google Play `QUERY_ALL_PACKAGES` is often a harder review hurdle than `VpnService`:** Listing *every* installed app (including system apps) requires `QUERY_ALL_PACKAGES`, which Google Play restricts aggressively. Starting with `<queries>` for launcher apps avoids that policy gate for user-installed apps, but means background-only/system packages are invisible unless you justify `QUERY_ALL_PACKAGES` in Play Console.
4. **Empty `addAllowedApplication()` footgun:** If you call `VpnService.Builder.establish()` with **zero** `addAllowedApplication()` calls, Android routes **ALL** apps into your blackhole VPN instead of none. When no apps are blocked, the VPN must either be torn down or configured to route only a dummy/self-excluded empty state (tearing down the TUN when the blocklist is empty is far cleaner and uses 0% overhead).

---

## 2. Environment & SDK Baseline (Handover Strategy Steps 1–2)

| Component | Detected Value | Recommendation |
|---|---|---|
| .NET SDK | `10.0.402` (MAUI `10.0.20`, Android `36.1.118`) | Ready to build `net10.0-android36.0` |
| Android SDK Platforms | `android-15`, `android-25`, `android-36` | Target SDK **36** (Android 16) — required for new Google Play submissions going forward |
| JDK | OpenJDK `21.0.13` | Compatible with Android SDK 36 tooling |
| Minimum SDK (`SupportedOSPlatformVersion`) | `24.0` (Android 7.0) from template | Recommend **API 26 (Android 8.0)** or **API 29 (Android 10)** for production: API 26 standardizes `NotificationChannel` and foreground service rules; API 29 adds `VpnService.Builder.setMetered(false)`. Keeping `24.0` in the PoC matches `AndroidHelloWorld` with simple runtime `OperatingSystem.IsAndroidVersionAtLeast(...)` guards. |

---

## 3. Deep Dive: Technical Questions from Handover Section 4

### 3.1 Application Identification & Package Visibility

- **Enumerating installed apps (Android 11 / API 30+):**
  - By default, `PackageManager.GetInstalledApplications()` only returns your own app and a tiny set of system packages.
  - **Path A (Play-friendly, used in this PoC):** Declare `<queries>` for `ACTION_MAIN` + `CATEGORY_LAUNCHER` in `AndroidManifest.xml`. This lets you list all user-launchable apps (Chrome, YouTube, Instagram, games, etc.) **without** requesting `QUERY_ALL_PACKAGES`.
  - **Path B (Full list including system/headless apps):** Request `<uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />`. Requires a Google Play Permissions Declaration Form and a review video proving why `<queries>` is insufficient for a device-wide firewall.
- **Shared UIDs (`android:sharedUserId`):**
  - Android's `VpnService` per-app routing operates at the **kernel UID level** (`uid` routing rules in `netd`), even though the Java/C# API accepts a package name.
  - If two packages share a UID (common among Google/OEM system apps, deprecated for new third-party apps since API 29), blocking one **blocks all packages sharing that UID**.
  - **Design implication:** Group or warn users when multiple packages share an `ApplicationInfo.Uid`.
- **Multiple Android User Profiles / Work Profiles:**
  - `VpnService` is strictly **per-user-profile**. A VPN running in the personal profile cannot see or block apps inside a Work Profile or Private Space (Android 15+). Users must install and enable the firewall separately inside each profile if they want coverage there.
- **System Applications:**
  - Many system apps *can* be added to `addAllowedApplication()`, **but** blocking core UIDs (like `com.google.android.gms`, `com.android.vending`, or `android` / UID 1000) can break notifications, Play Store updates, or connectivity checks (captive portal).
  - Some privileged system processes explicitly bind to the underlying physical network (`Network.bindSocket()` with `CONNECTIVITY_USE_RESTRICTED_NETWORKS`), bypassing `VpnService`. Do not promise 100% blocking of privileged OEM/OS daemons.

### 3.2 VPN Operation & Lifecycle

- **Restarting after device reboot:**
  - Two mechanisms exist:
    1. **`RECEIVE_BOOT_COMPLETED` BroadcastReceiver:** Starts the VPN service on boot. On Android 14/15+, starting a foreground service from `BOOT_COMPLETED` is restricted for some FGS types, though `VpnService` with `specialUse` / Always-on VPN has specific allowances.
    2. **Android's built-in "Always-on VPN" (`Settings → Network & internet → VPN → NetByApp → Always-on VPN`):** This is the **most reliable** reboot mechanism on Pixel/stock Android because the OS itself binds and starts your `VpnService` at boot with `VpnService.ServiceInterface` action — even before the user unlocks if Direct Boot is supported. Note: **Do NOT tell users to enable "Block connections without VPN"** unless the app is in block-all mode, because that setting blocks *unlisted* apps too when the VPN restarts.
- **Foreground service kills & OEM battery optimizers:**
  - On Pixel 8a (stock Android), a properly declared foreground service (`foregroundServiceType="specialUse"`) with a persistent low-priority notification is rarely killed.
  - On aggressive OEMs (Samsung, Xiaomi, OnePlus), Doze/App Standby may kill it unless the user sets Battery usage to **Unrestricted**.
  - Returning `StartCommandResult.Sticky` tells Android to recreate the service if it is killed under memory pressure (reloading persisted rules from disk).
- **Wi-Fi ↔ Mobile network transitions:**
  - In **blackhole mode** (`addAllowedApplication` for blocked apps only), you are **not** forwarding traffic to an upstream socket. Therefore, Wi-Fi ↔ 5G transitions do **not** break the TUN blackhole! Allowed apps are outside the VPN and transition normally via Android's `ConnectivityManager`.
  - Only if you later add **separate Wi-Fi vs. Mobile Data rules** (future feature) will you need a `ConnectivityManager.NetworkCallback` to rebuild the TUN whenever the active transport changes.
- **Detecting another VPN / Revocation:**
  - Calling `VpnService.Prepare(context)` returns a non-null `Intent` whenever your app does not currently hold VPN consent (including if another VPN took over).
  - If another VPN starts while NetByApp is running, or the user disconnects NetByApp in Android Settings, Android invokes `VpnService.OnRevoke()`. Your service **must** close the TUN `ParcelFileDescriptor`, stop the drain thread, stop foreground, and update UI state immediately.
- **Dynamic rule changes:**
  - `VpnService` **cannot** mutate `addAllowedApplication()` on a live TUN interface.
  - To apply a rule toggle, you **rebuild** by calling `builder.Establish()` with the updated package list, closing the old `ParcelFileDescriptor`, and swapping the drain loop to the new fd. This takes ~20–80 ms and requires **no reboot**.

### 3.3 Connectivity: IPv4, IPv6, DNS, QUIC & Bypass Vectors

- **IPv4 AND IPv6 (Critical!):**
  - If you only configure `AddAddress("10.215.0.1", 32)` and `AddRoute("0.0.0.0", 0)`, **all IPv6 traffic from blocked apps bypasses the VPN** on dual-stack mobile/Wi-Fi networks (very common on Pixel 8a!).
  - **Fix (implemented in PoC):** Always add both an IPv4 route (`0.0.0.0/0`) and an IPv6 ULA address + default route (`fd00:215::1/128`, `::/0`).
- **DNS Traffic & Private DNS (DoT):**
  - On Android, DNS lookups for apps are performed by the `netd` daemon on behalf of the app's UID. If you do not call `builder.AddDnsServer(...)`, `netd` may still resolve DNS over the underlying physical network for blocked apps (leaking DNS queries even though TCP/UDP data packets are dropped).
  - **Fix (implemented in PoC):** Add dummy non-routable DNS servers inside the TUN (`10.215.0.2` and `fd00:215::2`). Blocked apps' DNS queries are routed into the TUN and discarded.
  - **Caveat to test in Step 5:** Verify behavior when Android's **Private DNS (DNS-over-TLS)** is enabled on Pixel 8a — `netd` routes DoT for VPN-bound UIDs through the VPN network, so sinking `0.0.0.0/0` + `::/0` + dummy DNS should block it too, but confirm on hardware.
- **QUIC / UDP:**
  - Because `VpnService` captures at **Layer 3 (IP packets)**, TCP, UDP, QUIC (HTTP/3 over UDP 443), and ICMP are all equally routed into the TUN interface and discarded.
- **Multi-process applications:**
  - All processes of an app share the same Linux UID, so blocking the package blocks all of its background services and worker processes.
- **Potential bypass paths:**
  - Apps delegating downloads to `DownloadManager` (runs under Android's media/download UID, not the calling app's UID) or opening URLs in an allowed browser (Custom Tabs / WebView in another app) will use the target app's UID.
  - Apps using local IPC to Google Play Services (`com.google.android.gms`) for push notifications (FCM) will still receive pushes unless GMS itself is blocked (not recommended).
  - This is a fundamental property of UID-based firewalls and should be documented honestly to users.

### 3.4 Performance & Efficient Packet Discard

- **Zero busy-polling:** Call `builder.SetBlocking(true)` so `FileInputStream.Read(buffer)` sleeps in the Linux kernel (`epoll`/`read` wait queue) whenever no blocked app is sending packets. CPU usage when idle is effectively **0%**.
- **Zero per-packet allocations:** Allocate a single reusable `byte[32768]` buffer on the drain thread (matching standard MTU/GSO upper bounds) and discard bytes in place.
- **Why not C/JNI for the drain loop yet?**
  - A blocking `read()` on a TUN fd in managed C# (or Kotlin) only wakes up when a *blocked* app transmits a packet (typically exponential-backoff TCP SYN retries every 1s → 2s → 4s → 8s).
  - Unless Step 7 benchmarks show measurable CPU overhead under Scenario 4 (20 chatty blocked apps), native C/JNI adds build complexity for negligible gain.
- **Important nuance — TCP SYN retries vs. TCP RST:**
  - Silently dropping packets (blackhole) causes blocked apps to wait for TCP connect timeouts (often 10–30 seconds) and retry SYN packets.
  - That's the simplest, zero-parsing architecture (matching your handover). If Step 7 benchmarks show chatty apps draining battery via constant SYN retries, a *future* optimization is synthesizing a lightweight TCP RST / ICMP Port Unreachable response so apps fail fast in <5 ms. Do **not** build that unless benchmarks prove it's needed.

### 3.5 Separate Wi-Fi vs. Mobile Data (Future Feature Warning)

The handover rightly warns not to assume this is free:
- `VpnService.Builder` has no "block only on mobile" flag.
- Implementing it requires registering a `ConnectivityManager.NetworkCallback` to watch the active default network's `NetworkCapabilities` (`TransportWifi` vs. `TransportCellular`) and **rebuilding the TUN interface** with a different `addAllowedApplication()` list on every network transition.
- **Edge case:** During brief Wi-Fi/cellular handoffs or when both transports are active (e.g. "Mobile data always active" in Developer Options), packets can momentarily leak during the 20–80 ms rebuild window.

---

## 4. Google Play Policy & Store Compliance (Handover Section 7)

| Policy Area | Requirement | Risk Level |
|---|---|---|
| **`VpnService` Policy** (Help Center `12564964`) | Local firewalls are an **explicitly permitted exception** under *Device security apps (firewall)*. Must submit the Play Console VpnService declaration, explain the local VPN clearly in the store listing, and show an **in-app Prominent Disclosure + consent** *before* calling `VpnService.Prepare()`. | Medium (manageable if compliant from Day 1) |
| **Foreground Service `specialUse`** (Android 14+) | Must declare `FOREGROUND_SERVICE_SPECIAL_USE`, `foregroundServiceType="specialUse"`, and `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` in manifest + declare and record a short demo video in Play Console. | Medium (standard for VPNs on API 34+) |
| **`QUERY_ALL_PACKAGES`** | Heavily restricted. Avoid it if launcher-only `<queries>` satisfies MVP; if system/background apps are required, prepare a clear Play Console justification video. | **High** if requested without strong justification |
| **Honest Marketing** | Never claim to "restore Android's native INTERNET permission". State clearly: *"Uses Android's built-in local VPN service on your device to block selected apps from reaching the internet. No remote server, no data leaves your phone."* | Low (easy to get right) |

---

## 5. Recommended Next Steps (Following Handover Section 8)

1. **Deploy this minimal PoC** (`NetByApp`) to your **Google Pixel 8a** via USB (`adb`) or Release APK.
2. **Test Step 4 (Selective blocking):** Check Chrome (or a test browser), tap **Start Firewall**, confirm Chrome fails to load web pages while another browser (e.g., Firefox/DuckDuckGo) still works normally.
3. **Test Step 5 (IPv4, IPv6, DNS):** Visit `https://test-ipv6.com` or an IPv6-only endpoint and a fresh uncached domain in the blocked browser; confirm both fail and the PoC's **Dropped Packets** counter increments. Also test with Pixel's **Private DNS** set to Automatic / On.
4. **Test Step 6 (Transitions & Revocation):** Toggle Wi-Fi ↔ 5G while active; start another VPN to verify `OnRevoke()` cleanly resets UI state.
5. **Test Step 7 (Benchmarks):** Measure RAM (`adb shell dumpsys meminfo com.netbyapp.firewall`) and CPU/battery (`adb shell dumpsys batterystats`) across the 4 handover scenarios. Use those numbers to decide: **stay in .NET MAUI** or **split/port the production app to Kotlin**.
