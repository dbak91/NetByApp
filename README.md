# NetByApp — Ultra-Lightweight No-Root Android Per-App Firewall

**"Your apps. Your internet. Your control."**

- **Website:** [dbak91.co.uk/projects/netbyapp.html](https://dbak91.co.uk/projects/netbyapp.html)
- **Android Package ID:** `uk.co.dbak91.netbyapp`
- **Releases:** [GitHub Releases](https://github.com/dbak91/NetByApp/releases/latest) (signed under `dbak91.co.uk`, with SHA-256 checksums)

> **Upgrading from v1.0.0:** From v1.0.1 onward, NetByApp uses the `uk.co.dbak91.netbyapp` package ID and a dedicated `dbak91.co.uk` release signing key. Please uninstall the previous `com.netbyapp.firewall` build before installing v1.0.1+.

NetByApp lets ordinary Android users block or allow internet access per app **without root**, **without a remote VPN server**, **without ads or subscriptions**, and **without slowing down allowed apps**.

<img width="864" height="846" alt="Screenshot_20261221-094727" src="https://github.com/user-attachments/assets/1221e631-91de-4060-83dc-acf2fac5b09d" />

<img width="864" height="1920" alt="Screenshot_20261221-094743" src="https://github.com/user-attachments/assets/458dcf84-79d1-46ed-859b-3fee5671fc58" />



---

## Why NetByApp? (Core USPs)

- **~4.7 MB Resident RAM & ~219 KB APK:** Built in pure Kotlin + native Android SDK with **zero bloated UI frameworks**. The firewall runs inside an isolated `:vpn` background process (`0 KB` Graphics RAM, `572 KB` Java Heap, `176 KB` Code measured on a Google Pixel 8a).
- **Provably Offline — Zero `INTERNET` Permission:** Unlike proxy-based firewalls that require `android.permission.INTERNET` to forward traffic or download blocklists, NetByApp **does not request the `INTERNET` permission at all**. It is structurally impossible for NetByApp to phone home or transmit your data.
- **Pure Local Blackhole (Zero Proxy Overhead on Allowed Apps):** Only blocked apps enter the local IPv4 + IPv6 + DNS blackhole TUN interface (`setBlocking(true)` = 0% idle CPU, zero per-packet allocations). Allowed apps bypass the VPN completely with **zero added latency** and **zero TLS/QUIC breakage**.
- **Zero-Proxy Allowed-App Traffic Monitor (Optional + Battery Safeguarded):** Want to see which *allowed* apps are quietly burning data or packets before deciding to block them? Turn on optional usage monitoring powered by Android's kernel `NetworkStatsManager` (just 2 IPC calls, zero VPN proxying), protected by:
  - Explicitly **OFF** by default
  - Configurable **auto-off timer** (15 / 30 / 60 min live countdown)
  - Automatic cutoff at **≤20% unplugged battery** or when **Android Battery Saver** is active
  - Optional capped **Activity Log** (max 60 entries)
- **2-Step Guided Setup (Zero Clutter):**
  1. **Default policy:** *Block all and allow specific* (whitelist) **or** *Allow all and block specific* (blacklist).
  2. **Network mode:** *Global (Wi-Fi + Mobile)* **or** *Per Wi-Fi / Mobile* (watches physical network transitions automatically).
- **Survives Recents Swipe with a Clean Notification Shade:** Runs in its own `:vpn` process (`stopWithTask="false"`) so swiping the app out of Recents frees 100% of UI memory while the firewall keeps running. Does not request `POST_NOTIFICATIONS`, keeping your notification shade free of persistent notification clutter on Android 13+.
- **Silent Boot Persistence (ON by default):** Automatically and silently resumes your firewall after reboot & unlock (and supports Android's built-in **Always-on VPN**).
- **Minimal Package Visibility:** Uses `<queries>` for launcher apps rather than requesting `QUERY_ALL_PACKAGES`, plus an optional manual package input under `Show other options ▸`.

---

## Measured Footprint (Google Pixel 8a, Release Build)

| Metric | Measured Value |
|---|---|
| Signed Release APK Size | **~219 KB** (`224 KB`) |
| Resident `:vpn` Process (`TOTAL PSS`) | **4.73 MB** (`4,844 KB`) |
| Resident Graphics RAM | **0 KB** |
| Resident Java Heap | **572 KB** |
| Resident Code in RAM | **176 KB** |
| Idle CPU (blocking TUN `read()`) | **~0%** |

---

## How It Works (Honest Technical Disclosure)

NetByApp uses Android's public [`VpnService`](https://developer.android.com/develop/connectivity/vpn) API to create a **local on-device blackhole TUN interface** (`10.215.0.1/32` IPv4 + `fd00:215::1/128` IPv6 + dummy IPv4/IPv6 DNS sinks) and routes only blocked apps' UIDs into it using `addAllowedApplication()` (blacklist mode) or `addDisallowedApplication()` (whitelist mode).

**Important Android Platform Limitations (No Marketing Hype):**
- NetByApp does **not** modify or restore Android's native `INTERNET` permission—it simulates per-app internet blocking locally using Android's supported `VpnService` API.
- Android allows **one active VPN per user profile**, so NetByApp cannot run simultaneously with a commercial remote VPN (WireGuard, NordVPN, etc.) in the same profile.
- On first start, Android displays its standard one-time system VPN consent dialog (`com.android.vpndialogs`) and shows Android's small built-in VPN key icon in the status bar while active.
- Work Profiles / Private Space require separate instances if you want coverage inside those profiles.

See [docs/TECHNICAL_FEASIBILITY_REVIEW.md](docs/TECHNICAL_FEASIBILITY_REVIEW.md) for the full architectural review.

---

## Building from Source

Requirements: JDK 17/21 and Android SDK 36 (`local.properties` with `sdk.dir=...`).

```powershell
# Debug APK
.\gradlew.bat assembleDebug

# Signed Release APK (DPAPI PKCS12 signing under dbak91.co.uk)
.\scripts\Initialize-ReleaseSigning.ps1 # first release only
.\scripts\Publish-Sideload.ps1
```

Release signing keys live locally in `release-signing/` (`netbyapp-release.p12` + DPAPI-encrypted `password.dpapi`) and are excluded from Git via `.gitignore`.
