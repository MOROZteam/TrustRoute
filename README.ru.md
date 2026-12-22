<div align="center">

# 🛡️ TrustRoute

**Нативный Android-клиент для протокола [TrustTunnel](https://github.com/TrustTunnel/TrustTunnel) с полноценным движком маршрутизации GeoIP / GeoSite**

[![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?logo=android&logoColor=white)](https://developer.android.com/)
[![Min SDK](https://img.shields.io/badge/Min%20SDK-24%20(Android%207.0+)-informational)](#требования-и-сборка)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20%7C%20Material%203-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![License: MIT](https://img.shields.io/badge/License-MIT-success.svg)](#лицензия)

[English](README.md) | **Русский**

*Работает в двух режимах: системный VPN (TUN) и локальный прокси SOCKS5 / HTTP CONNECT.*

<p>
  <a href="https://github.com/MOROZteam/TrustRoute/releases/latest/download/app-release.apk">
    <img src="https://img.shields.io/badge/%D0%A1%D0%9A%D0%90%D0%A7%D0%90%D0%A2%D0%AC_%D0%9F%D0%9E%D0%A1%D0%9B%D0%95%D0%94%D0%9D%D0%AE%D0%AE_%D0%92%D0%95%D0%A0%D0%A1%D0%98%D0%AE-app--release.apk-2EA043?style=for-the-badge&logo=android&logoColor=white" alt="Скачать последнюю версию (app-release.apk)" height="48">
  </a>
</p>

[Скриншоты](#-скриншоты) • [Возможности](#-возможности) • [Режимы работы](#-режимы-работы) • [Маршрутизация](#-движок-маршрутизации-geoip--geosite) • [Архитектура](#-архитектура-и-производительность) • [Сборка](#-требования-и-сборка) • [Благодарности](#-разработчики-и-благодарности)

</div>

---

## 📖 О проекте

**TrustRoute** — это современное Android-приложение, созданное **MOROZ team**, которое объединяет зашифрованный транспорт протокола **TrustTunnel** (HTTP/2 `h2` и HTTP/1.1 `CONNECT` с мультиплексированием UDP через `_udp2`) и высокопроизводительный движок маршрутизации трафика на базе **GeoIP / GeoSite** (`.dat` файлы формата Xray/V2Ray).

Приложение написано полностью на **Kotlin** и **Jetpack Compose (Material 3)**, поддерживает **русский и английский** языки, светлую и тёмную (OLED-friendly) темы и оптимизировано для быстрой работы в браузере при минимальном потреблении батареи в фоне.

---

## 📱 Скриншоты

<div align="center">

| Режим VPN | Локальный прокси | Базы GeoIP / GeoSite | Правила маршрутизации |
| :---: | :---: | :---: | :---: |
| <img src="public/assets/aistudio/screenshot_1_78e5ef68.png" alt="Режим VPN" width="200"> | <img src="public/assets/aistudio/screenshot_2_eef2593c.png" alt="Локальный прокси" width="200"> | <img src="public/assets/aistudio/screenshot_3_34edf924.png" alt="Базы GeoIP / GeoSite" width="200"> | <img src="public/assets/aistudio/screenshot_4_ecec669d.png" alt="Правила маршрутизации" width="200"> |

</div>

---

## ✨ Возможности

### 🌐 VPN и прокси-клиент TrustTunnel
- **HTTP/2 (`h2`) и HTTP/1.1 `CONNECT`** с автоматическим согласованием через ALPN.
- **Мультиплексирование UDP (`_udp2`)** для WebRTC, DNS и другого UDP-трафика с мягким backoff при кратковременных сбоях сети.
- **Поддержка `tt://` ссылок и QR-кодов** — быстрый импорт серверов через deep link, вставку URI, **офлайн-сканер QR-кодов** (CameraX с фонариком и поддержкой инвертированных QR из тёмной темы) или выбор изображения с QR из галереи (Photo Picker), а также копирование ссылки из профиля.
- **Гибкие настройки профиля сервера:**
  - пользовательский `SNI` и прямое указание `IP:port` в обход DNS;
  - базовая аутентификация (`Basic Auth`) и проверка подключения/учётных данных (ping/probe);
  - **X-Padding обфускация** (случайный заголовок в `CONNECT`-запросах);
  - отключение проверки TLS-сертификата (`Skip TLS`) для самоподписанных сертификатов.
- **Защита от утечек и гибкая сеть:**
  - DNS-over-UDP с автоматическим fallback на DNS-over-TCP через туннель, кэшированием и coalescing параллельных одинаковых запросов;
  - опциональное **полное отключение IPv6** (принудительный IPv4 для серверов без IPv6);
  - извлечение `SNI` из TLS `ClientHello` для точной доменной маршрутизации в VPN-режиме.

### 🧭 Движок маршрутизации GeoIP / GeoSite
- **Собственный парсер Protobuf `.dat` на чистом Kotlin** (`V2RayDatParser`) без тяжёлых нативных зависимостей.
- **Быстрые структуры данных:** `IpRadixTree` для IPv4/IPv6 CIDR и `DomainMatcher` (trie) для доменов, поддоменов и регулярных правил.
- **Гибкие правила `PROXY` / `DIRECT` / `BLOCK`** с приоритетами (сортировка вверх/вниз), фильтрацией по протоколу (`TCP`, `UDP`, `ANY`) и портам (например, `443` или `80,8080-8090`).
- **Готовые пресеты маршрутизации:**
  - *RU Direct + Block Ads* — локальные сети и RU-трафик напрямую, реклама блокируется, остальное через TrustTunnel;
  - *Только выбранное через VPN* — `DIRECT` по умолчанию, проксируются только нужные категории;
  - *Весь трафик через VPN* — частные подсети напрямую, весь остальной трафик через туннель.
- **Загрузка и управление базами `.dat`:**
  - встроенные источники: **runetfreedom (RU / CIS)**, **Loyalsoldier `v2ray-rules-dat`**, **v2fly (official)**;
  - поддержка прямых HTTPS-ссылок и локального импорта файлов `.dat` через системный пикер (без широких разрешений на хранилище);
  - поиск по странам и категориям, быстрое создание правила прямо из найденного тега.

### 🛠️ Инструменты и мониторинг
- **Route Tester** — проверка любого домена, URL или IPv4/IPv6 по загруженным базам и правилам с пошаговой трассировкой (Rule Trace), опциональным DNS-запросом, временем поиска и историей проверок.
- **Живой журнал соединений (Live Log)** — отображение активных подключений, сработавших правил и ошибок, фильтрация (`All` / `Proxy & Block` / `Errors only`), настройка буфера, переключение логирования DNS и создание правила в один тап прямо из строки лога.
- **Живая скорость в уведомлении** — раздельная статистика скачивания/отдачи и суммарного трафика для `Proxy` и `Direct` в системном уведомлении.
- **Экспорт и интеграция (`Export`):**
  - `trusttunnel_routing.json` — правила маршрутизации в формате JSON (v2);
  - `trusttunnel_client.toml` — конфигурация TOML (legacy);
  - `routing_engine.hpp` — заготовка ядра маршрутизации на C++;
  - `vpn_plugin_api.dart` — контракт Pigeon API для интеграции с Flutter-клиентом.

### 🌍 Интерфейс и удобство
- **Jetpack Compose + Material Design 3** с тёмной (OLED) и светлой темами.
- **Локализация:** русский (`ru`) и английский (`en`), выбор языка в настройках или следование системе.
- **Локальное хранение данных в Room** (профили серверов, правила маршрутизации, история проверок) с автовосстановлением состояния и правил после перезапуска сервиса (`START_STICKY`).
- **Раздел «О приложении»** со ссылками на разработчиков приложения, репозиторий протокола и текст лицензии MIT.

---

## 🔄 Режимы работы

| Режим | Описание | Когда использовать |
| :--- | :--- | :--- |
| **VPN (TUN)** | Системный `VpnService` с пользовательским TCP-стеком, отложенным SNI-сниффингом, DNS-перехватом и `_udp2`. | Для маршрутизации всего трафика на устройстве. |
| **Local Proxy** | Локальный foreground-сервис **SOCKS5** (по умолчанию порт `10808`) и **HTTP/HTTPS CONNECT** (`10809`) с опциональным доступом по LAN (`0.0.0.0`). | Если нужно использовать TrustTunnel без VPN-разрешения или раздать прокси другим устройствам в Wi-Fi сети. |

---

## ⚡ Архитектура и производительность

TrustRoute спроектирован так, чтобы **экономить ресурсы и батарею в фоне**, не жертвуя скоростью открытия сайтов:

- **Изолированный эластичный пул потоков для ретрансляции** (`relayDispatcher` на базе `Executors.newCachedThreadPool` с daemon-потоками) — блокирующий ввод/вывод сокетов не забивает общий пул `Dispatchers.IO`, исключая задержки при открытии новых страниц и DNS-запросах. В простое потоки автоматически завершаются.
- **Сбалансированные таймауты** — `8 с` на подключение, `10 с` на рукопожатие, `45 с` для открытых keep-alive потоков, `5 с` на DNS через туннель и `1.2 с` на прямой UDP-фолбэк.
- **Низкие накладные расходы в фоне:**
  - быстрый zero-allocation пропуск пустых TCP ACK-пакетов;
  - zero-allocation парсеры IPv4 и целевого хоста;
  - примитивные ключи потоков (`FlowKey`) вместо строковых аллокаций;
  - DNS-кэш (TTL `30–600 с`) и объединение параллельных одинаковых запросов (`inFlightDns`);
  - пакетное обновление статистики и логов через `VpnRuntimeBus` с адаптивным режимом при выключенном экране.
- **Защита от утечек ресурсов** — гарантированное закрытие сокетов/FD при ошибках подключения, ограничение размера HTTP/2 фреймов и автоочистка неактивных сессий.

---

## 📁 Структура проекта

```text
app/src/main/java/com/example/
├── MainActivity.kt              # Точка входа, навигация, темы и bottom sheets
├── LocaleHelper.kt              # Переключение языка (System / EN / RU)
├── data/
│   ├── AppDatabase.kt           # Room БД (профили, правила, история тестов)
│   ├── GeoAssetRepository.kt    # Загрузка, импорт и парсинг geoip/geosite.dat
│   └── PresetRules.kt           # Готовые пресеты правил маршрутизации
├── engine/
│   ├── V2RayDatParser.kt        # Pure-Kotlin Protobuf-парсер .dat файлов
│   ├── IpRadixTree.kt           # Radix-дерево для быстрого поиска IPv4/IPv6 CIDR
│   ├── DomainMatcher.kt         # Trie-матчер для доменов и поддоменов
│   ├── RoutingEngine.kt         # Движок сопоставления правил с трассировкой
│   └── RoutingModels.kt         # Модели правил, действий и результатов поиска
├── export/
│   └── TrustTunnelExporter.kt   # Генератор JSON, TOML, C++ (.hpp) и Pigeon (.dart)
├── vpn/
│   ├── TrustTunnelVpnService.kt      # Системный VpnService (TUN + TCP/UDP/_udp2)
│   ├── LocalProxyService.kt          # Локальный SOCKS5 / HTTP CONNECT сервис
│   ├── TrustTunnelProtocolClient.kt  # Клиент HTTP/2 (h2), HTTP/1.1 и _udp2
│   ├── PacketParser.kt               # Парсер IPv4/TCP/UDP/DNS и TLS ClientHello SNI
│   ├── TrustTunnelDeepLink.kt        # Парсер и генератор ссылок tt://
│   ├── TrustTunnelModels.kt          # Модели профилей и конфигурации прокси
│   └── VpnRuntimeBus.kt              # Реактивная шина состояния, скоростей и логов
└── ui/
    ├── MainViewModel.kt         # Состояние экранов и координация репозиториев
    ├── screens/                 # VPN, Rules, Tester, Assets, Export
    ├── components/              # Профили, правила, настройки, More и About
    └── theme/                   # Material 3 палитра, типографика и формы
```

---

## 🔧 Требования и сборка

### Требования
- **Android Studio** (с поддержкой AGP `9.1.1` и Kotlin `2.4.21`)
- **JDK 11+**
- **Android 7.0 (API 24)** или выше для запуска приложения (`compileSdk = 37`, `targetSdk = 37`)

### Клонирование и сборка

```bash
git clone https://github.com/MOROZteam/TrustRoute.git
cd TrustRoute

# Сборка debug APK
./gradlew assembleDebug

# Запуск модульных и Robolectric-тестов
./gradlew :app:testDebugUnitTest
```

> **Примечание:** Для работы приложения не требуются внешние API-ключи, облачные аккаунты или Firebase — все профили, правила и `.dat`-базы хранятся локально на устройстве.

---

## 🔐 Разрешения Android

| Разрешение | Назначение |
| :--- | :--- |
| `INTERNET` | Подключение к TrustTunnel-серверу и загрузка `.dat`-баз |
| `ACCESS_NETWORK_STATE` | Отслеживание состояния сети |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Стабильная работа VPN и локального прокси в фоне |
| `POST_NOTIFICATIONS` | Уведомление о статусе подключения и живой скорости |
| `BIND_VPN_SERVICE` | Системная привязка `TrustTunnelVpnService` |
| `CAMERA` | Необязательно — сканирование QR-кодов с `tt://` ключом (наличие камеры не требуется) |

Приложение **не запрашивает** широкие разрешения на чтение медиа/хранилища — импорт файлов `.dat` и картинок с QR-кодом выполняется через системные пикеры Android.

---

## 🛠 Стек технологий

- **Язык:** Kotlin `2.4.21`, Coroutines & Flow
- **UI:** Jetpack Compose (BOM `2026.06.01`), Material Design 3
- **Хранение данных:** Room `2.7.0` (KSP `2.3.14`)
- **Сеть:** OkHttp `4.10.0` (загрузка `.dat`-баз), собственные реализации HTTP/2 `h2` / HTTP/1.1 `CONNECT` / `_udp2`
- **QR-сканер:** CameraX `1.5.0`, ZXing Core `3.5.4` (полностью офлайн, без Google Play Services)
- **Тестирование:** JUnit 4, Robolectric `4.16.1`, Compose UI Test, Coroutines Test

---

## 👥 Разработчики и благодарности

- **Разработчик приложения:** [MOROZ team](https://github.com/MOROZteam)
- **Разработчики протокола:** [TrustTunnel by AdGuard](https://github.com/TrustTunnel/TrustTunnel) — современный зашифрованный VPN-протокол поверх HTTP/2 и HTTP/3
- **Поддерживаемые наборы правил:** [runetfreedom](https://github.com/runetfreedom), [Loyalsoldier/v2ray-rules-dat](https://github.com/Loyalsoldier/v2ray-rules-dat), [v2fly](https://github.com/v2fly)

---

## 📄 Лицензия

Проект распространяется под лицензией **MIT**. Вы можете свободно использовать, копировать, изменять, объединять, публиковать и распространять исходный код при условии сохранения уведомления об авторских правах и текста лицензии.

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
