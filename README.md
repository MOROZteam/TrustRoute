<div align="center">

# 🛡️ TrustRoute

**A native Android client for the [TrustTunnel](https://github.com/TrustTunnel/TrustTunnel) protocol with a full-featured GeoIP / GeoSite routing engine**

[![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?logo=android&logoColor=white)](https://developer.android.com/)
[![Min SDK](https://img.shields.io/badge/Min%20SDK-24%20(Android%207.0+)-informational)](#requirements--build)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20%7C%20Material%203-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![License: MIT](https://img.shields.io/badge/License-MIT-success.svg)](#license)

**English** | [Русский](README.ru.md)

*Dual operating modes: system-wide VPN (TUN) and local SOCKS5 / HTTP CONNECT proxy.*

<p>
  <a href="https://github.com/MOROZteam/TrustRoute/releases/latest/download/app-release.apk">
    <img src="https://img.shields.io/badge/DOWNLOAD_LATEST_APK-app--release.apk-2EA043?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest Release (app-release.apk)" height="48">
  </a>
</p>

[Screenshots](#-screenshots) • [Features](#-features) • [Operating Modes](#-operating-modes) • [Architecture](#-architecture--performance) • [Project Structure](#-project-structure) • [Build](#-requirements--build) • [Credits](#-developers--credits)

</div>

---

## 📖 About

**TrustRoute** is a modern Android application built by **MOROZ team** that combines the encrypted **TrustTunnel** transport protocol (HTTP/2 `h2` and HTTP/1.1 `CONNECT` with `_udp2` UDP multiplexing) with a fast, pure-Kotlin **GeoIP / GeoSite** routing engine (Xray/V2Ray `.dat` format).

Built entirely with **Kotlin** and **Jetpack Compose (Material 3)**, TrustRoute supports **English and Russian**, light and dark (OLED-friendly) themes, and is tuned for snappy web browsing with minimal background battery usage.

---

## 📱 Screenshots

<div align="center">

| VPN Mode | Local Proxy Mode | GeoIP / GeoSite Assets | Routing Rules |
| :---: | :---: | :---: | :---: |
| <img src="public/assets/aistudio/screenshot_1_78e5ef68.png" alt="VPN Mode" width="200"> | <img src="public/assets/aistudio/screenshot_2_eef2593c.png" alt="Local Proxy Mode" width="200"> | <img src="public/assets/aistudio/screenshot_3_34edf924.png" alt="GeoIP / GeoSite Assets" width="200"> | <img src="public/assets/aistudio/screenshot_4_ecec669d.png" alt="Routing Rules" width="200"> |

</div>

---

## ✨ Features

### 🌐 TrustTunnel VPN & Proxy Client
- **HTTP/2 (`h2`) and HTTP/1.1 `CONNECT`** with automatic ALPN negotiation.
- **UDP multiplexing (`_udp2`)** for WebRTC, DNS, and general UDP traffic with gentle backoff on transient network drops.
- **`tt://` deep link & QR code support** — import server profiles via URI links, clipboard paste, **offline QR code scanning** (CameraX with flashlight toggle and dark-mode QR support), or picking a QR image from the gallery (Photo Picker), plus share/copy from any saved profile.
- **Flexible server profile settings:**
  - custom `SNI` and direct `IP:port` override (bypassing DNS);
  - `Basic Auth` credentials with built-in connection probe (latency & auth check);
  - **X-Padding obfuscation** (randomized header added to `CONNECT` requests);
  - optional TLS verification bypass (`Skip TLS`) for self-signed certificates.
- **Network control & leak protection:**
  - DNS-over-UDP with automatic fallback to DNS-over-TCP through the tunnel, TTL caching, and in-flight request coalescing;
  - optional **complete IPv6 disable** (IPv4-only mode for endpoints without IPv6);
  - deferred TLS `ClientHello` **SNI sniffing** for accurate domain-based routing in VPN mode.

### 🧭 GeoIP / GeoSite Routing Engine
- **Pure-Kotlin Protobuf `.dat` parser** (`V2RayDatParser`) with no heavy native dependencies.
- **Fast lookups:** `IpRadixTree` for IPv4/IPv6 CIDR matching and `DomainMatcher` (trie) for domains, subdomains, and rules.
- **Prioritized `PROXY` / `DIRECT` / `BLOCK` rules** with drag-free reorder (up/down), protocol filters (`TCP`, `UDP`, `ANY`), and port ranges (e.g., `443` or `80,8080-8090`).
- **Built-in routing presets:**
  - *RU Direct + Block Ads* — private subnets and RU traffic go direct, ads are blocked, everything else uses TrustTunnel;
  - *Selected Only via VPN* — `DIRECT` by default; only selected categories go through TrustTunnel;
  - *All Traffic via VPN* — private subnets go direct, all remaining traffic routes through the tunnel.
- **`.dat` Asset Management:**
  - built-in sources: **runetfreedom (RU / CIS)**, **Loyalsoldier `v2ray-rules-dat`**, and **v2fly (official)**;
  - custom direct HTTPS URLs and local `.dat` file import via the system file picker (no broad storage permissions);
  - searchable country/category browser with one-tap rule creation.

### 🛠️ Tools & Monitoring
- **Route Tester** — test any domain, URL, or IPv4/IPv6 address against loaded `.dat` databases and active rules with step-by-step Rule Trace, optional DNS resolution, lookup timing, and test history.
- **Live Connection Log** — real-time connections, matched rules, and errors with filtering (`All` / `Proxy & Block` / `Errors only`), configurable buffer size, DNS logging toggle, and one-tap rule creation from any log entry.
- **Live Speed Notification** — separate `Proxy` and `Direct` download/upload speeds and total counters right in the persistent notification.
- **Export & Integration (`Export`):**
  - `trusttunnel_routing.json` — routing rules in JSON format (v2);
  - `trusttunnel_client.toml` — legacy TOML configuration;
  - `routing_engine.hpp` — C++ routing core blueprint;
  - `vpn_plugin_api.dart` — Pigeon API contract for Flutter client integration.

### 🌍 Interface & Convenience
- **Jetpack Compose + Material Design 3** with OLED-friendly dark and light themes.
- **Localization:** English (`en`) and Russian (`ru`), with system default or manual override.
- **Local persistence via Room** (server profiles, routing rules, test history) with automatic state and rules restoration on service restart (`START_STICKY`).
- **About sheet** linking to the app developers, the TrustTunnel protocol repository, and the MIT license notice.

---

## 🔄 Operating Modes

| Mode | Description | Best For |
| :--- | :--- | :--- |
| **VPN (TUN)** | System `VpnService` with a user-space TCP stack, deferred SNI sniffing, DNS interception, and `_udp2` multiplexing. | Routing all device traffic system-wide. |
| **Local Proxy** | Foreground **SOCKS5** (default port `10808`) and **HTTP/HTTPS CONNECT** (`10809`) proxy with optional LAN access (`0.0.0.0`). | Using TrustTunnel without VPN permission or sharing the proxy over local Wi-Fi. |

---

## ⚡ Architecture & Performance

TrustRoute is tuned to **minimize background CPU and battery drain** without slowing down browsing:

- **Dedicated elastic relay thread pool** (`relayDispatcher` backed by `Executors.newCachedThreadPool` with daemon threads) — blocking socket I/O never starves the shared `Dispatchers.IO` pool, keeping new page loads and DNS lookups snappy. Idle threads terminate automatically.
- **Balanced timeouts** — `8 s` connect, `10 s` handshake, `45 s` idle keep-alive read timeout, `5 s` DNS-over-tunnel, and `1.2 s` direct UDP DNS fallback.
- **Low background overhead:**
  - fast zero-allocation skip for pure empty TCP ACK packets;
  - zero-allocation IPv4 and target-host parsers;
  - primitive `FlowKey` map keys instead of string allocations;
  - DNS response caching (`30–600 s` TTL) and parallel duplicate query coalescing (`inFlightDns`);
  - batched UI/log/stats updates via `VpnRuntimeBus` with screen-off awareness.
- **Leak & bounds protection** — guaranteed socket/FD cleanup on connect failures, HTTP/2 frame size guards, and automatic pruning of stale sessions.

---

## 📁 Project Structure

```text
app/src/main/java/com/example/
├── MainActivity.kt              # Entry point, navigation, themes, and bottom sheets
├── LocaleHelper.kt              # Runtime language switching (System / EN / RU)
├── data/
│   ├── AppDatabase.kt           # Room DB (profiles, rules, tester history)
│   ├── GeoAssetRepository.kt    # Download, import, and parsing of geoip/geosite.dat
│   └── PresetRules.kt           # Built-in routing rule presets
├── engine/
│   ├── V2RayDatParser.kt        # Pure-Kotlin Protobuf parser for .dat files
│   ├── IpRadixTree.kt           # Radix tree for fast IPv4/IPv6 CIDR matching
│   ├── DomainMatcher.kt         # Trie matcher for domains and subdomains
│   ├── RoutingEngine.kt         # Rule evaluation engine with trace output
│   └── RoutingModels.kt         # Rule, action, and lookup result models
├── export/
│   └── TrustTunnelExporter.kt   # JSON, TOML, C++ (.hpp), and Pigeon (.dart) exporter
├── vpn/
│   ├── TrustTunnelVpnService.kt      # System VpnService (TUN + TCP/UDP/_udp2)
│   ├── LocalProxyService.kt          # Local SOCKS5 / HTTP CONNECT service
│   ├── TrustTunnelProtocolClient.kt  # HTTP/2 (h2), HTTP/1.1, and _udp2 client
│   ├── PacketParser.kt               # IPv4/TCP/UDP/DNS & TLS ClientHello SNI parser
│   ├── TrustTunnelDeepLink.kt        # tt:// URI parser and builder
│   ├── TrustTunnelModels.kt          # Server profile and proxy config models
│   └── VpnRuntimeBus.kt              # Reactive state, live speed, and log bus
└── ui/
    ├── MainViewModel.kt         # Screen state and repository coordination
    ├── screens/                 # VPN, Rules, Tester, Assets, Export
    ├── components/              # Profile editor, rule editor, settings, More & About
    └── theme/                   # Material 3 color schemes, typography, and shapes
```

---

## 🔧 Requirements & Build

### Requirements
- **Android Studio** (supporting AGP `9.1.1` and Kotlin `2.4.21`)
- **JDK 11+**
- **Android 7.0 (API 24)** or newer (`compileSdk = 37`, `targetSdk = 37`)

### Clone & Build

```bash
git clone https://github.com/MOROZteam/TrustRoute.git
cd TrustRoute

# Build debug APK
./gradlew assembleDebug

# Run unit and Robolectric tests
./gradlew :app:testDebugUnitTest
```

> **Note:** No external API keys, cloud accounts, or Firebase setup are required — all profiles, rules, and `.dat` databases are stored locally on the device.

---

## 🔐 Android Permissions

| Permission | Purpose |
| :--- | :--- |
| `INTERNET` | Connect to TrustTunnel servers and download `.dat` databases |
| `ACCESS_NETWORK_STATE` | Monitor network connectivity |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keep VPN and local proxy services reliable in the background |
| `POST_NOTIFICATIONS` | Display connection status and live speed notification |
| `BIND_VPN_SERVICE` | System binding for `TrustTunnelVpnService` |
| `CAMERA` | Optional — scan `tt://` QR codes to add server profiles (`camera` hardware not required) |

TrustRoute does **not** request broad storage/media permissions — `.dat` and QR image imports use the zero-permission Android system file/photo pickers.

---

## 🛠 Tech Stack

- **Language:** Kotlin `2.4.21`, Coroutines & Flow
- **UI:** Jetpack Compose (BOM `2026.06.01`), Material Design 3
- **Persistence:** Room `2.7.0` (KSP `2.3.14`)
- **Networking:** OkHttp `4.10.0` (for `.dat` downloads), custom HTTP/2 `h2` / HTTP/1.1 `CONNECT` / `_udp2` implementations
- **QR Scanning:** CameraX `1.5.0`, ZXing Core `3.5.4` (100% offline, no Play Services required)
- **Testing:** JUnit 4, Robolectric `4.16.1`, Compose UI Test, Coroutines Test

---

## 👥 Developers & Credits

- **App Developer:** [MOROZ team](https://github.com/MOROZteam)
- **Protocol Developers:** [TrustTunnel by AdGuard](https://github.com/TrustTunnel/TrustTunnel) — modern encrypted VPN protocol over HTTP/2 and HTTP/3
- **Supported Rulesets:** [runetfreedom](https://github.com/runetfreedom), [Loyalsoldier/v2ray-rules-dat](https://github.com/Loyalsoldier/v2ray-rules-dat), [v2fly](https://github.com/v2fly)

---

## 📄 License

This project is licensed under the **MIT License**.

```text
MIT License

Copyright (c) 2026 MOROZ team

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
