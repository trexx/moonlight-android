# Moonlight for Android — trexx fork

Sunshine client for Android TV. A fork of [Moonlight for Android](https://github.com/moonlight-stream/moonlight-android), the
open-source client for [Sunshine](https://github.com/LizardByte/Sunshine) and NVIDIA GameStream,
cut down for Android TV boxes and tuned for latency. It runs on any device with **Android 11
(API 30)** or newer and an **ARM CPU** (`arm64-v8a` or `armeabi-v7a`; there is no x86 build),
targets Sunshine hosts, and is English-only.

## Overview

### Screenshots

<table>
  <tr>
    <td><img src="docs/screenshots/browse.webp" alt="Browse screen: navigation rail, host band and app grid" width="100%"></td>
    <td><img src="docs/screenshots/settings.webp" alt="Settings root: six screens and the build label" width="100%"></td>
  </tr>
  <tr>
    <td align="center"><sub>Browse — rail, hosts, apps</sub></td>
    <td align="center"><sub>Settings — six screens, build in the corner</sub></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/game-menu.webp" alt="In-stream game menu over a running stream" width="100%"></td>
    <td><img src="docs/screenshots/perf-overlay.webp" alt="Performance overlay with FPS and network latency plots" width="100%"></td>
  </tr>
  <tr>
    <td align="center"><sub>In-stream menu (Back, or hold Start)</sub></td>
    <td align="center"><sub>Performance overlay, toggled mid-stream</sub></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/special-keys.webp" alt="Send special keys submenu" width="100%"></td>
    <td><img src="docs/screenshots/controllers.webp" alt="Controllers submenu with Xbox wireless pairing and headphone audio" width="100%"></td>
  </tr>
  <tr>
    <td align="center"><sub>Special keys the client would otherwise swallow</sub></td>
    <td align="center"><sub>Controllers — pairing and pad headphone audio</sub></td>
  </tr>
</table>

Taken on an Android TV box streaming Steam from Sunshine.

### What this fork changes

#### Controllers

* **Xbox Wireless Adapter, natively.** The USB dongle is driven by a GIP driver derived from
  [medusalix/xow](https://github.com/medusalix/xow) (`d335d602`, see
  [`UPSTREAM.md`](app/src/main/jni/xow_driver/UPSTREAM.md)) — no Bluetooth, no root, several
  pads on one adapter. Since the port:
  * **Audio to the pad's headphone jack**, wirelessly or over a cable (isochronous USB),
    toggled per pad from the in-stream menu
  * Both security handshakes, v1 RSA and v2 ECDH
  * Fragmented-message reassembly
  * Battery reporting
  * A guide-LED brightness setting
* **Switch Pro Controller over USB with motion.** Gyro, accelerometer and rumble reach the
  host, with factory and user calibration read from the pad's flash. Opt-in: both USB-driver
  settings must be on, otherwise the kernel driver keeps it.
* **More pads recognised.** SDL controller database refreshed (529 → 613 devices, tracked by a
  scheduled CI job), Xbox Series init over USB, 8BitDo Xbox-mode pads, PowerA Pro (Switch)
  matched by name, Steam controllers reported as their own type.

#### Streaming and latency

* Picture data is written straight into the decoder's input buffer; the min-latency pacer
  stamps frames with SurfaceFlinger's own clock, so stale frames are dropped instead of
  queued; the output queue is an int ring buffer; ADPF performance hints report the frame's
  work (API 31 and newer).
* Per-controller and per-packet allocation, JNI round-trips and logging are off the hot paths,
  and the overlay is formatted off the decode thread.
* Frame timestamps in microseconds end-to-end; fractional refresh rates (59.94) actually reach
  Sunshine; FEC on [nanors](https://github.com/sleepybishop/nanors).
* HEVC reference-frame invalidation is withheld from Amlogic decoders that corrupt with it;
  AV1 RFI backs off after a decoder crash.
* Settings: **stream encryption** (None / Audio only / Audio and video — it used to be
  silently decided by the CPU), **intra refresh**, and a **per-install client ID** so Sunshine
  can tell clients apart.
* Launches retry, pairing is cancellable, and a malformed app list or a broken `GameManager`
  no longer crashes the app.

#### Audio

* **Low-latency AAudio output**, used automatically on boxes that refuse AudioTrack's fast path
  and available as a setting on the rest — a lock-free ring buffer feeding the realtime callback,
  surround masks passed straight through, AudioTrack as the fallback.
* **Continuous audio** (opt-in) keeps a Sunshine host sending during silence, so a quiet stream
  and a dead one no longer look the same.
* libopus 1.6.1.

#### UI

* **Browse screen rebuilt** on the platform framework: a rail (Add PC, Settings), a host band
  and one fixed-size app grid, with d-pad focus rings and TV overscan in the layout.
* **In-stream menu** on Back or a held Start: on-screen keyboard, special keys (Esc, F11,
  Alt+Enter, Alt+F4, Ctrl+V, Ctrl+Shift+Esc, Win, Win+D, Win+G, Win+Shift+Left, Shift+Tab),
  controller options, the performance overlay, and Disconnect. **Back no longer ends the
  stream**, and holding Start no longer toggles mouse emulation — both are in the menu now.
* **One menu style everywhere.** Host, app and in-stream menus share one presenter and one row
  size; no input device gets a different form.
* **Settings in six screens** — Video & Display, Audio, Controllers, Mouse & Keyboard, Host &
  Connection, Advanced & Diagnostics — with the build's version and commit in the corner.
* **The on-screen keyboard types keystrokes**, so games see them, with a preview strip that
  echoes the line being typed and host-side text reconciled against what the IME has.

#### Diagnostics

* The overlay reports FEC recovery, decrypt failures (only when non-zero), the worst frame of
  the window and host processing latency, and plots FPS in/out and network latency against
  time. It can be toggled mid-stream, and is formatted off the decode thread.
* Debug builds also keep per-frame latency **percentiles** and emit Perfetto trace spans on the
  video path; both are compiled out of release.
* Every stream ends with a summary in the log, not just the ones that crash.

#### Under the hood

* **Mbed TLS 4.1** (TF-PSA-Crypto 1.1.2) on its PSA API replaces OpenSSL 1.1.1 for stream
  crypto, built from a submodule with only AES-CBC, AES-GCM and CTR-DRBG. Hardware AES is
  compiled in for both ABIs, including the ARMv8 extensions in the 32-bit build. Native
  library: 2.2 MB → ~0.4 MB, and 22 MB of prebuilt static libraries left the repository.
* Both native libraries export only their JNI entry points, so the linker drops whatever the app
  never calls, without patching any vendored source. That takes about 10% off
  `libmoonlight-core.so` and about 45% off the Xbox driver, which now has libusb linked in
  rather than shipped as a third library. Calls inside each library skip the PLT.
* Toolchain, kept current by Renovate except for the JDK, NDK and compileSdk, which are bumped by hand:
  * AGP 9.5.3, Gradle 9.9.4, Java 25, NDK r30
  * compileSdk 37.2, minSdk 30, targetSdk 34
  * OkHttp 5.5.1, BouncyCastle 1.87, libusb 1.0.30
* Raising minSdk to 30 removed 111 OS-version checks and the rooted build flavour; the branch is
  roughly 48,000 lines lighter than upstream.
* A JVM unit test suite (`./gradlew testDebugUnitTest`) with coverage, run by CI alongside the
  build; CI also reports APK size and DEX method count against main.

#### Removed

Each of these was deleted rather than carried:

* mDNS host discovery — PCs are added by address
* Translations — the fork is English-only
* GeForce Experience-specific handling
* Pen and touchscreen input — controller touchpads still work
* The in-app help `WebView`
* The metered-network bitrate
* The system equalizer
* Wake-on-LAN and STUN
* The on-screen virtual controller
* Picture-in-picture, DeX and multi-window
* Phone-vibrator rumble and phone-sensor motion
* The network connection test
* The "small box art" and "Soft keyboard text input" settings

## Usage

### Installing

It is not published to any store. Build it from source (below) or take the signed APK from a
[Build workflow](.github/workflows/build.yml) run. Upstream's own releases are on
[moonlight-stream.org](https://moonlight-stream.org), with a [Discord](https://moonlight-stream.org/discord).

Each [Build workflow](.github/workflows/build.yml) run uploads the signed release APK as the
`moonlight-android.apk` artifact and a signed debug APK as `moonlight-android-debug.apk`. Both are
signed with the same key, so CI builds install over one another without an uninstall (which
would lose host pairing). The debug build's application ID has a `.debug` suffix, so it installs
alongside the release one.

## Development

### Building

* Install Android Studio, a JDK 17 or later to start `./gradlew`, and Python 3.
* `git submodule update --init --recursive`
* `git fetch --depth=1 origin '+refs/tags/v*:refs/tags/v*'` — `versionName` comes from the
  highest `v*` tag, and a clone without one fails to configure.
* `./gradlew assembleRelease` (or Android Studio). The pinned NDK is downloaded automatically,
  and so is the JDK named in `gradle/gradle-daemon-jvm.properties` if it is not installed. That
  one JDK, Temurin at that version, runs the Gradle daemon, is what CI installs, and is the Java
  source and bytecode level; change it with
  `./gradlew updateDaemonJvm --jvm-version=<N> --jvm-vendor=adoptium`.

**Carried patches.** Upstream fixes this fork needs but that have not merged are kept as diffs
under [`patches/`](patches) and applied to the submodule's working tree before `ndk-build` by
[`scripts/apply-native-patches.py`](scripts/apply-native-patches.py), which runs from
`preBuild` (hence Python). The submodule pointer never moves, so the parent repo still shows
exactly which upstream commit is built against. Currently carried against `moonlight-common-c`
(pinned at `44e770a`):

* Decrypt-failure counters ([`0002`](patches/moonlight-common-c/0002-count-decrypt-failures.patch))
* No ENet throttling of input packets ([`0003`](patches/moonlight-common-c/0003-never-throttle-input.patch))

Patches are dropped once upstream covers them: the atomics patch (0004) went when upstream adopted
C11 atomics, and the intra-refresh patch (0005) when upstream merged the same change as `0d92c94`.

**Submodule updates.** Renovate proposes new `moonlight-common-c` and `mini-sps-patcher`
commits and new libusb and TF-PSA-Crypto (1.1 LTS) release tags as pull requests, and never merges
them on its own: CI shows the patches still apply and the code builds, not that streaming still
behaves.

### Testing

`./gradlew testDebugUnitTest` runs the JVM tests on any machine, without a device or the NDK.
Everything that touches input, audio or the decoder needs real hardware and a real host;
[`HARDWARE_TESTING.md`](HARDWARE_TESTING.md) is the checklist of what has been verified, on
what, and what is still outstanding. [`CLAUDE.md`](CLAUDE.md) holds the engineering rules —
which paths are hot, what may not be allocated on them, and how to instrument a change.

### CI

* [`build.yml`](.github/workflows/build.yml) runs on pull requests, pushes to `main` and on
  demand. One job runs the unit tests with JaCoCo coverage; the other builds the release and
  debug APKs, runs `lintRelease` and `lintDebug`, measures APK size and DEX method count (compared
  against the latest `main` run on pull requests), then signs and uploads both APKs.
* [`check-sdl-controller-db.yml`](.github/workflows/check-sdl-controller-db.yml) runs every three
  months (or on demand) and compares the vendored SDL controller database against SDL upstream.

## Releases

Releasing is tagging: `versionName` comes from the highest `v*` tag (see `app/build.gradle`), and
`versionCode` is set by hand in `app/build.gradle`. There is no separate release workflow; the
signed APKs come from Build workflow runs.

### Signing

The Build workflow zipaligns and signs both APKs with the keystore stored in the `KEYSTORE`
repository secret (alias `androiddebugkey`); the build job fails if the secret is missing.

## License

GNU General Public License v3 — see [`LICENSE.txt`](LICENSE.txt).

### Credits

Moonlight is the work of [Cameron Gutman](https://github.com/cgutman),
[Diego Waxemberg](https://github.com/dwaxemberg), [Aaron Neyer](https://github.com/Aaronneyer)
and [Andrew Hennessy](https://github.com/yetanothername), students at
[Case Western](http://case.edu), and was started as a project at [MHacks](http://mhacks.org).
Moonlight also has a [PC client](https://github.com/moonlight-stream/moonlight-qt) and an
[iOS/tvOS client](https://github.com/moonlight-stream/moonlight-ios).

The Xbox Wireless Adapter driver is derived from [xow](https://github.com/medusalix/xow) by
medusalix, ported to Android by [Hakusai Zhang](https://github.com/xm1994), and first brought
to Moonlight by [summershrimp](https://github.com/summershrimp) in
[moonlight-android#1415](https://github.com/moonlight-stream/moonlight-android/pull/1415)
([branch](https://github.com/summershrimp/moonlight-android/tree/xow-support)). The GIP
protocol work draws on [xone](https://github.com/medusalix/xone) and Microsoft's published
[GIP USB spec](docs/ms-gipusb-spec.pdf).

Backported from upstream Moonlight:

* [moonlight-android#1219](https://github.com/moonlight-stream/moonlight-android/pull/1219) — Allow toggling performance overlay while streaming
* [moonlight-android#1461](https://github.com/moonlight-stream/moonlight-android/pull/1461) — Add vendor 8BitDo to XboxOneController
* [moonlight-android#1478](https://github.com/moonlight-stream/moonlight-android/pull/1478) — Add Xbox Series S/X controllers to the Xbox One driver
* [moonlight-android#1516](https://github.com/moonlight-stream/moonlight-android/pull/1516) — Update UI helper to not fail on Meta Quest devices
* [moonlight-android#1565](https://github.com/moonlight-stream/moonlight-android/pull/1565) — Disable HEVC RFI on unconfirmed Amlogic decoders
* [moonlight-android#1582](https://github.com/moonlight-stream/moonlight-android/pull/1582) — Fix missing shift modifier for plus key
* [moonlight-common-c#97](https://github.com/moonlight-stream/moonlight-common-c/pull/97) — Intra refresh support (since merged upstream)
* [moonlight-common-c#147](https://github.com/moonlight-stream/moonlight-common-c/pull/147) — Request an IDR frame when the FEC queue reports a loss without RFI

From ClassicOldSong's Artemis fork:

* [ClassicOldSong#571](https://github.com/ClassicOldSong/moonlight-android/pull/571) — Add PowerA Pro controller support
* [ClassicOldSong#567](https://github.com/ClassicOldSong/moonlight-android/pull/567) — Native AAudio low-latency renderer, which diagnosed
  the AudioTrack fast-path problem behind upstream issues
  [#1423](https://github.com/moonlight-stream/moonlight-android/issues/1423),
  [#1238](https://github.com/moonlight-stream/moonlight-android/issues/1238) and
  [#1161](https://github.com/moonlight-stream/moonlight-android/issues/1161) (audio delay on
  Android TV). This fork's renderer is its own implementation, not a port.
