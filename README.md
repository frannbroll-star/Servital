# Servital (Android)

A free, open-source Android synthesizer inspired by the Serum workflow, built on top of the open-source [Vital](https://github.com/mtytel/vital) / [Vial](https://github.com) C++ audio engine by **Matt Tytel**.

> **Disclaimer:** Independent community project licensed under GPLv3. Not affiliated with, endorsed by, or associated with Vital Audio or Xfer Records.

## Features
- C++ Vital / Vial audio engine compiled via JNI and [Oboe](https://github.com).
- Touch UI built with Kotlin and Jetpack Compose featuring calibrated envelopes, LFOs, and a full modulation matrix.
- Software Arpeggiator (`ARP`) with pattern banks and a procedural Noise Oscillator.

## Build (Android)
1. Open the project in **Android Studio** (with NDK and CMake installed) or run the **GitHub Actions** workflow.
2. Build the `debug` or `release` variant (`./gradlew assembleDebug`) to generate the `.apk`.

## Credits & License
- **Original Engine:** Copyright © 2013–2019 **Matt Tytel** ([Vital](https://github.com/mtytel/vital)) and [Vial](https://github.com) contributors.
- **Android Audio & UI:** Google Oboe & Jetpack Compose (Apache-2.0).
- **License:** This project is licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE).
