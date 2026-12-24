# Duino-Coin-Android-AVR-Miner
📱⛏️ Bring your old Android phones back to life! An open-source Android APK USB-OTG bridge for the Duino-Coin PC AVR Miner workflow. Turn forgotten smartphones into energy-efficient DUCO mining hosts for your Arduino boards!

<div align="center">

[![Duino-Coin](https://raw.githubusercontent.com/duino-coin/duino-coin/master/Resources/ducobanner.png)](https://duinocoin.com)

# ᕲ Duino-Coin Android AVR Miner

### Bridge Duino-Coin AVR mining through your Android device 📱⛏️

**An Android (API 14+) adaptation of the Duino-Coin PC AVR Miner**

![Android](https://img.shields.io/badge/Android-4.0%2B%20(API%2014--27)-3DDC84?logo=android&logoColor=white) ![Java](https://img.shields.io/badge/Java-8%20%2F%20JDK%2011-orange) ![Gradle](https://img.shields.io/badge/Build-Gradle%206.7.1-02303A?logo=gradle) ![Status](https://img.shields.io/badge/Status-Working%20Prototype-brightgreen) ![DUCO](https://img.shields.io/badge/Duino--Coin-DUCO--S1-blue)

[Duino-Coin website](https://duinocoin.com) • [Official Duino-Coin repository](https://github.com/duino-coin/duino-coin) • [Companion PC Emulator](https://github.com/Snelli-1/Snelli-Graphical-AVR-Miner)

</div>

<img width="1080" height="1920" alt="Screenshot_20261223-233456_DUCO AVR Bridge" src="https://github.com/user-attachments/assets/3294ce53-ab0e-423d-ab35-1594de5c3b77" />

---

Duino-Coin is a simple, eco-friendly cryptocurrency that can be mined with many different devices, including Arduino boards, ESP boards, Raspberry Pis and computers. This community project brings the **PC AVR Miner workflow to Android**, letting older smartphones act as low-power USB-OTG mining bridges instead of leaving a full desktop PC running 24/7.

> **Development status:** The first working Android APK is up and running on GitHub.
>
> **Disclaimer:** This is an independently developed community project, **not an official release or endorsement by the Duino-Coin team**.

## 🌟 Key features

| | |
| :---: | :--- |
| 📱 | **Legacy Android support (`minSdkVersion 14`)**: Built to run on older Android 4.0+ phones and tablets as well as newer devices (tested on Samsung SM-A520F / Android 8.0.0) |
| 🔌 | **Multi-hub USB-OTG bridge**: Independent worker thread per attached AVR board across USB hubs and docks with composite device keys (`deviceName + VID:PID + serial`) and attach/detach debounce |
| 🎛️ | **Dynamic baud-rate scan**: Automatic top-down redundancy scan (`230400 → 115200 → 57600 → 38400 → 19200 → 9600`) |
| 🩺 | **3-attempt startup self-test & quarantine**: Measures min/max serial + pool RTT with incremental timeouts; skips non-responsive boards without blocking other workers |
| 🌐 | **Zero-config pool discovery & Kolka compliance**: Uses `getPool` with internal fallback pool/port defaults; accepts network-authoritative `AVR` difficulty and authentic AVR `elapsed_us` hashrate |
| 📡 | **Optional Heartbeat & Snapshot Report**: Non-blocking monitoring API heartbeat and one-tap diagnostic snapshot for troubleshooting legacy phones |
| 🖥️ | **Cyberpunk "hackerman" UI**: Pitch-black theme, sharp `0dp` borders, neon green/cyan monospace terminal log, and custom Duino-Coin AVR Miner launcher icon |

## ⚙️ Technical specifications

| Specification | Information |
| :--- | :--- |
| Package ID | `com.duco.avrbridge` |
| Platform & API range | Android 4.0+ (`minSdkVersion 14`, `compileSdkVersion 27` / `targetSdkVersion 27`) |
| Primary live test device | Samsung Galaxy A5 2017 (`SM-A520F`, Android 8.0.0 / API 26, USB-C OTG) |
| Target microcontrollers | Arduino Uno / Nano (ATmega328P baseline), Mega 2560 (`VID:9025 PID:67`), LGT8F328P, BBC micro:bit V1.5 |
| Language & Build | Java 8 (built with JDK 11) • Gradle 6.7.1 • Android SDK Platform 27 |
| USB Serial layer | `usb-serial-for-android` / `UsbSerial` (`CH340`, `FTDI`, `CP2102`, `CDC-ACM`) |
| Permissions | `INTERNET`, `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `READ/WRITE_EXTERNAL_STORAGE`, `android.hardware.usb.host` |
| Protocol parity | [Duino-Coin AVR_Miner.py](https://github.com/duino-coin/duino-coin/blob/master/AVR_Miner.py) & [Snelli-Graphical-AVR-Miner](https://github.com/Snelli-1/Snelli-Graphical-AVR-Miner) (`PING/PONG`, `JOB,<user>,AVR[,<key>]`, `<nonce>,<elapsed_us>,<DUCOID>`) |
| Algorithm | DUCO-S1 (offloaded to attached AVR microcontrollers) |

## 📥 Getting started

### The easy way (APK installation)

1. Visit the **Releases** section of this repository.
2. Download the latest `Duino-Coin-Android-AVR-Miner.apk`.
3. On your Android device, allow installation from **Unknown Sources** (or **Install unknown apps** on Android 8+).
4. Connect your Arduino board(s) via a **USB-OTG adapter** (use a powered USB hub for multiple boards or Mega 2560s).
5. Enter your Duino-Coin username and start mining — pool discovery and baud-rate scanning run automatically.

**Please avoid unofficial APK mirrors.**

### The hard way (building from source)

- **Requirements:** JDK 11, Android SDK Command-Line Tools (`platforms;android-27`, `build-tools;27.0.3`), Gradle 6.7.1.
- **CLI Build:** Run `./gradlew assembleDebug` (or `gradle assembleDebug`) from the project root with `JAVA_HOME` pointing to JDK 11.
- **Output:** The compiled APK is placed at `dist/Duino-Coin-Android-AVR-Miner.apk`.

## 📊 Mining and energy efficiency

Offloading SHA-1 (`DUCO-S1`) hashing to attached AVR boards via an old smartphone aims to cut idle power draw compared to keeping an older PC or laptop running 24/7.

- 📱 Phone model and Android version
- 🔌 Attached AVR boards / hub setup
- ⛏️ Hashrate in H/s (typical Arduino Uno/Nano baseline: ~`360 ± 50 H/s` at network-assigned AVR diff)
- ⚡ Measured wall power in W
- 🌡️ Temperature and long-term stability

## 🤝 Contributing

For bug reports, include your phone model, Android version, attached AVR board(s) / VID:PID, and the **Snapshot Report** output. **Never share passwords, tokens, or mining keys.**

## ⚠️ Responsible mining

Only mine on hardware you own or are authorized to use. Monitor battery health and device temperatures, especially on older phones. Do not leave devices with damaged or swollen batteries charging or mining unattended.

## 📜 Credits and license

This project is inspired by the [Duino-Coin project](https://github.com/duino-coin/duino-coin) and its [PC AVR Miner](https://github.com/duino-coin/duino-coin/blob/master/AVR_Miner.py).

The upstream Duino-Coin repository is distributed under the MIT License. **Duino-Coin is the work of its respective creators and contributors. This Android adaptation is an independent community effort.**

---

<div align="center">

### 🎄 Merry DUCO Christmas, comrades! 🎄

**Give your old Android phones a second life! 📱♻️⛏️**

*Made with persistence, Java, Gradle, and more debugging than originally planned.*

[ᕲ Duino-Coin](https://duinocoin.com) • [Official GitHub](https://github.com/duino-coin/duino-coin)

</div>
