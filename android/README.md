# MuseDive for Android — source

Android port of [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone)
by notef and neighbors. User documentation is in [../ANDROID.md](../ANDROID.md);
this file is for building and reading the code.

## Licence and provenance

Apache License 2.0, same as upstream — see [../LICENSE](../LICENSE) and keep
[../NOTICE](../NOTICE) with any redistribution. The NOTICE credits matter here
too: the pairing and bridge protocols descend from the Muse Gadget SDK
(Meta Platforms, Apache 2.0) via upstream, and upstream itself adapted parts of
ESP32 iPhone Agent (Henry Yuan, MIT). This port is new Java code written against
upstream's documented and observable behaviour — protocol constants, framing,
command names and status strings match upstream exactly because interoperability
requires it; no upstream files, binaries or artwork were copied. The launcher
icon is drawn for this port.

Independent community project. No affiliation with Meta, Apple or Google.

## Shape of the code

Java 11, **zero library dependencies**, minSdk 30, target/compile 34,
package `io.github.papilion.musedive`. No Kotlin, no AndroidX, no OkHttp:
own JSON, own RFC 6455 WebSocket over SSLSocket, pure-Java X25519 (the platform
one needs API 33), ChaCha20-Poly1305 from `javax.crypto`, programmatic Views.
That is not asceticism for its own sake — it keeps the whole app auditable and
lets it build with nothing but `javac` and the SDK tools.

```
app/src/main/java/io/github/papilion/musedive/
  core/      JSON, shared types, armed state
  protocol/  crypto, Noise, Muse bridge, pairing record/session, voice notes
  phone/     accessibility service, command controller, ADVPILOT 1 plans
  app/       activity, waiting foreground service, QS tile, relay
  voice/     16 kHz recorder (upstream end-of-turn rules), talk controller
  ble/       BLE pairing peripheral (GATT server + advertising)
```

Code holds no `R` references: resources are named only from the manifest and
XML. That is what makes the Gradle-free build below possible.

## Build

### Gradle (what CI does)

Needs JDK 17 and Gradle 8.7+ (AGP 8.5.2). There is deliberately no wrapper jar
in the repo; CI pins Gradle 8.7 with `gradle/actions/setup-gradle`.

```sh
cd android
gradle testDebugUnitTest
gradle assembleRelease
```

Release is **debug-signed on purpose** — no keystore in the repo. Installable,
not store-publishable, and the signature proves nothing about the builder.
CI (`.github/workflows/android.yml`) builds and tests on `android/**` changes
and publishes APK + SHA256 on `android-v*` tags.

### Without Gradle

```sh
cd android
./build-local.sh            # or ./build-local.sh /path/to/out.apk
```

`javac -> d8 -> aapt2 compile/link -> zipalign -> apksigner`, debug-signed.
Finds tools in `$MUSEDIVE_TOOLS`, then `$ANDROID_HOME` + `$JAVA_HOME`.
Version code/name live in both `app/build.gradle` and `build-local.sh` — keep
them in step.

## Things to know before changing it

- **Armed is the whole safety model.** Commands run only while the user has the
  app waiting, the persistent notification is up the entire time, and stop
  disarms before it disconnects. Do not add a path that acts while not armed
  (the in-app plan/click tests are the exception, because the user just pressed
  them, and they say so on screen).
- **Protocol constants are not style.** BLE UUIDs, 0xFE chunk framing, status
  strings, command names/timeouts, allowed server hosts and the voice
  end-of-turn thresholds match upstream. Change them only with upstream.
- **No secrets in logs.** Tokens pass through memory and KeyStore-sealed
  storage only.
- **Foreground-service types** are `dataSync|microphone|camera`, claimed
  dynamically: Android refuses a microphone/camera FGS without the runtime
  permission. Android 15 caps dataSync at 6 h/day; that is documented, not
  worked around.
- **BLE name:** Android advertises the adapter name or none, so pairing
  temporarily renames the adapter to `MG-and` and restores it. If you find a
  cleaner way that the official app accepts, take it.
- Not ported, on purpose: QR scanning, overlay bubble, ESP32 AdvLink board,
  widgets/Live Activities. See ../ANDROID.md for the replacements.
