# MayhemHub Android 

Made by **[8a8dev](https://8a8.dev)** · [Download the latest APK](https://github.com/8a8dev/MayhemHub/releases/latest)

I couldnt get the browser to pick up the portapack on the web (hackrf.app) on my android, so instead i made an apk to utilize the existing usbserialbridge and it works perfectly* <---- *kinda but it works lol.

MayhemHub is a custom, high-performance Android companion application designed to bridge native Android USB OTG Serial connections directly with the web-based HackRF and PortaPack Mayhem firmware controller interface ([hackrf.app](https://hackrf.app)).

This app wraps the web-based remote control panel inside a custom Jetpack Compose WebView and maps the low-level Android USB Host API directly into standard WebSerial / WebUSB JavaScript APIs. This eliminates the need for special mobile browsers or root privileges to control your PortaPack Mayhem from your phone.

---

## 🚀 Key Features

* **Native USB-to-WebView Serial Bridge**: `UsbSerialBridge` talks CDC ACM directly to the PortaPack (`1d50:6018`) over the Android USB Host API. No root, no special browser.
* **Low-latency data path**: a dedicated high-priority read thread hands every USB packet to the page immediately; bursts are coalesced only while the UI thread is busy, so there is never an artificial delay. Writes are queued on their own USB thread so the page never blocks on a transfer.
* **Spec-compatible Web Serial polyfill**: `navigator.serial` is installed *before* hackrf.app's scripts run (document-start injection), with real `connect`/`disconnect` events, synchronous `getInfo()`, `getSignals()`/`setSignals()`, and correct close/re-open behaviour.
* **Plug and play**: plugging in the PortaPack can launch MayhemHub, and the page auto-connects once USB permission is granted (tick *"Always open MayhemHub"* to skip the prompt next time). Unplugging is detected instantly.
* **Feels like a native app**: hackrf.app's website header, footer and welcome banner are hidden, zoom / text-selection / overscroll are off, and the native bar uses the page's own colours. The site's links (wiki, firmware releases, Discord) are in the ⋮ menu.
* **Survives rotation**: rotating or folding the phone no longer reloads the page or drops the connection.
* **Keeps the screen on** while connected, and works offline from cache after the first load.
* **Locked to hackrf.app**: other links open in your browser, so the USB bridge is never exposed to other sites.

---

## ⚡ Troubleshooting the "Squealing / White Screen" Brownout

### The Problem
When plugging a PortaPack directly into some Android phones via a simple USB OTG cable, clicking control buttons may cause:
1. **A pure white screen** on the PortaPack.
2. **A loud, high-pitched squealing or buzzing noise** coming from the PortaPack.
3. **Complete freezing** or unresponsiveness of the device.

### The Root Cause
The PortaPack with HackRF consumes significant power (**~500mA**). When active or processing radio tasks, its power consumption spikes. Many Android phones restrict USB OTG current output to **100mA - 300mA** to protect their internal batteries, causing a **power brownout (voltage drop)** on the PortaPack.

### How to Fix It
1. **Use an Externally-Powered Hub / Y-Cable**: Use a USB-C OTG Y-cable or a portable USB-C hub with a **PD Power Delivery port** plugged into a power bank or wall charger. This supplies clean, external 5V power to the HackRF/PortaPack while keeping the data lines connected to your phone.
2. **Increase Phone Battery Charge**: Keep your phone's battery above 50% (Tested on a Samsung Galaxy 23 FE, the device would not work under 23 percent battery and gave a massively degraded preformance if the portapack is low in battery) Many Android kernels aggressively throttle USB OTG power output when the phone is on low battery.
3. **Verify Mayhem Settings**: Make sure you are **not** in HackRF mode but in PortaPack mode. MayhemHub shows *"HackRF mode – no serial"* in the status bar if it is.

---

## 🛠️ Getting Started & Installation

### Option 1: Quick Install via Available APK 
Grab the newest APK from the releases page:
1.  Visit **[Latest release](https://github.com/8a8dev/MayhemHub/releases/latest)**
2.  Download the `MayhemHub-*.apk` file and open it on your phone (allow installing from your browser/file manager if asked)
3.  Enjoy.

> Upgrading from v.01? Uninstall the old MayhemHub first; the APKs are signed with different keys.

### Option 2: Build from Source (Gradle)
1. Open the project folder in **Android Studio** (or install the Android SDK and set `ANDROID_HOME`).
2. Make sure you have **JDK 17+** configured.
3. Build the debug APK with the included Gradle wrapper:
   ```bash
   ./gradlew :app:assembleDebug      # Windows: gradlew.bat :app:assembleDebug
   ```
4. Find your generated APK at:
   `app/build/outputs/apk/debug/app-debug.apk`

To build a signed release APK, pass your keystore through the environment:
```bash
KEYSTORE_PATH=/path/to/upload.jks STORE_PASSWORD=... KEY_PASSWORD=... KEY_ALIAS=upload ./gradlew :app:assembleRelease
```

### Tests
```bash
./gradlew :app:testDebugUnitTest   # Kotlin unit tests
node scripts/test-polyfill.mjs     # Web Serial polyfill, replaying hackrf.app's call sequence
```

---

## 🔌 Connection Procedure
1. Enable **USB OTG** in your Android system settings (if your phone doesn't enable it automatically).
2. Connect your HackRF/PortaPack to your phone using a high-quality USB OTG cable (or powered Y-cable).
3. Android asks whether to open **MayhemHub** and allow USB access → tap **OK** (tick *Always* to skip this next time).
4. The page connects automatically. If it doesn't, tap **Connect** in the MayhemHub status bar or the web UI's own connect button.

<p align="center">
  <img src="docs/connection-setup.jpg" width="720" alt="PortaPack connected to an Android phone through a powered USB-C hub, with MayhemHub showing the live PortaPack screen" />
  <br />
  <em>PortaPack → powered USB-C hub (PD port on a charger) → phone, with MayhemHub mirroring the live screen.</em>
</p>

### Older screenshots (v.01)

<img width="364" height="814" alt="image" src="https://github.com/user-attachments/assets/256e96fd-7c53-4301-90d7-c7051a38229a" />
<img width="1080" height="2340" alt="Screenshot_20260706_124834_MayhemHub" src="https://github.com/user-attachments/assets/fb71f512-27b8-4837-af71-708800b02594" />
<img width="1080" height="2340" alt="Screenshot_20260706_124812_MayhemHub" src="https://github.com/user-attachments/assets/b7725856-2836-46ee-a9c7-13203f005f21" />


