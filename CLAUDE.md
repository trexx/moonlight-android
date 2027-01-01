# Working on moonlight-trexx

A fork of the Moonlight Android game streaming client, targeting a deliberately narrow set of
hardware. Latency is the product. A change that adds a millisecond to the frame path is a
regression even if every test passes.

Read this before changing code. The rules below are not stylistic preferences — each one exists
because the alternative has cost something here.

---

## Non-negotiables

1. **New functionality ships with tests.** No exceptions for "it's small" or "it's UI-adjacent".
   If the logic genuinely cannot be reached from a JVM test, extract the part that can be — see
   *Testing* below for how that has been done four times already.
2. **Comments are updated with the code they describe.** A stale comment is worse than no
   comment: it actively misleads the next reader. When you change behaviour, re-read every
   comment and Javadoc in the blast radius and correct them in the same commit.
3. **New code carries comments explaining *why*.** Not what — the code says what. Explain the
   constraint, the device that misbehaved, the spec that demands it. Match the density of the
   surrounding file; this codebase comments heavily and deliberately.
4. **Every change states its latency and performance impact.** Say which paths it touches and
   at what frequency. "No impact" is a valid answer, but it must be an answer, not an omission.
5. **New features are instrumented.** Use the existing surfaces (see *Profiling*). A feature
   whose behaviour cannot be observed on a real device cannot be debugged on one.
6. **Dead and legacy code is removed, not left in place.** The supported hardware is narrow and
   known. Version checks, workarounds and fallbacks for devices outside it are dead weight.
7. **Code is modernised as it is touched**, and dependencies are kept current. See
   *Modernisation* for what the source level actually allows here.

---

## Build and test

```bash
./gradlew testDebugUnitTest        # ~30 s, no NDK, no device
./gradlew jacocoTestReport         # coverage -> app/build/reports/jacoco/
./gradlew compileDebugJavaWithJavac # fastest check for Java-only changes
./gradlew assembleRelease lintRelease # what CI gates on; runs ndk-build for both ABIs, slow
```

Toolchain: AGP and every library in `gradle/libs.versions.toml`, Gradle in
`gradle/wrapper/gradle-wrapper.properties`, the NDK in `app/build.gradle.kts`. The build scripts are
Kotlin DSL with a version catalog, as in android-shakeytroll and android-torrtv. Versions are not
repeated here because Renovate moves them. The JDK version
and vendor (Temurin) are set once, in `gradle/gradle-daemon-jvm.properties`: Gradle runs its daemon
on that JDK, both CI jobs read the version for `setup-java`, the root `build.gradle.kts` reads it once,
and `app/build.gradle.kts` takes the toolchain and source/target level from there, the same pattern
android-shakeytroll and android-torrtv use. Change it only with
`./gradlew updateDaemonJvm --jvm-version=<N> --jvm-vendor=adoptium`, and read the toolchain
comment in `app/build.gradle.kts` before going past 26. None of the Renovate managers enabled here
reads that file, so a JDK bump is always by hand. The JDK and NDK are downloaded automatically.
`git submodule update --init --recursive` is required before any native build.

`versionName` is the highest `v<major>.<minor>*` tag in the clone, and the settings screen shows
it with the commit. Releasing is tagging. A clone with no such tag fails to configure —
`git fetch --depth=1 origin '+refs/tags/v*:refs/tags/v*'`, which CI runs after checkout.
`versionCode` is still set by hand.

Run `lintRelease` explicitly when touching anything UI or API-level related — it catches a
broader issue set than the `lintVitalRelease` that `assembleRelease` triggers on its own.

---

## Performance rules

**Know which path you are on.** These run per frame or faster:

| Path | Frequency | File |
|---|---|---|
| `submitDecodeUnit()`, `startPicData()` | per decode unit — ≥ once per frame, several times per IDR | `MediaCodecDecoderRenderer.java` |
| Output / render loop | per frame | `MediaCodecDecoderRenderer.java` |
| `ProConController.handleRead()` | ~120 Hz per controller | `ProConController.java` |

These run once, at setup, and are effectively free:

- Everything in `MediaCodecHelper` (`initialize()` and the decoder-capability queries)
- `GlRendererParser` — GPU identification from the GL renderer string
- `StickCalibration.loadLeftStickFlash()` / `loadRightStickFlash()`

On the per-frame paths specifically:

- **No allocation.** No `new`, no boxing, no string concatenation, no lambda capture.
- **No clock indirection.** Read `SystemClock.uptimeMillis()` directly; do not route it through
  an injected clock or supplier. Where a test needs to control time, pass the timestamp in as a
  parameter instead — `VideoStats.getFps(long)` is the pattern to copy.
- **No virtual dispatch added for testability.** Extract pure logic into a separate class that
  the hot path calls once at setup, rather than making the hot path itself polymorphic.
- **No logging.** `LimeLog` on a per-frame path is a per-frame string build.

**Do not let instrumentation perturb what it measures.** The perf overlay is the cautionary
example: when visible, it does ~10 resource lookups, three JNI round-trips and two allocations
on the decode submission thread, once per second. That is why `PerfOverlayListener` exposes
`isPerfOverlayVisible()` — the decoder checks it *before* building anything. Copy that guard
pattern for any new instrumentation, and prefer accumulating cheap counters on the hot path
while doing formatting and aggregation off it.

**Diagnostics, profiling and metrics that cost anything per frame — even when the overlay is off —
belong in debug builds only.** Guard them with `BuildConfig.DEBUG`, which is a compile-time
constant, so the bytecode is absent from release rather than merely unreached. The overlay guard
above handles the cost of *displaying* metrics; it does nothing about the cost of *collecting*
them, and collection is the part that runs sixty times a second. If a metric is worth having in
release, take it from something already paying that cost — `MediaCodec.getMetrics()` exposes the
framework's own decoder latency and frame counters for one call per second, rather than timing
every frame yourself.

**A metric that can be wrong is worse than no metric.** `Average decoding time` read a flat
`0.00 ms` for as long as it existed, because it subtracted moonlight-common-c's clock from
`SystemClock`, so every sample failed the sanity filter. It read `0.00` through a total decoder
hang too, which sent a day of debugging at the network, the host, the CPU and the display before
the decoder. If a number cannot be trusted, delete it rather than leaving it on screen.

**When benchmarking, do not trust overlay numbers.** Harvest the end-of-stream summary
(`globalVideoStats`) instead, so the measurement cost is not attributed to the change. The overlay
still perturbs what it measures — it adds a second layer to the composition pass, and its
formatting costs the decode thread — so compare overlay-on with overlay-on.

It does **not**, however, force GPU composition. That claim stood here until it was measured, and
it is wrong: the Shield's Tegra composer routes every layer through a scratch buffer whatever is
on screen, so there is no per-frame plane to be knocked off. `HARDWARE_TESTING.md` section 14 has
the dumps. Do not reason about hardware overlay planes on this box without re-reading it.

---

## Testing

Unit tests are JVM tests under `app/src/test/java`. They run on any machine, need no device and
no NDK, and are the only automated verification this project has.

**What is testable, and the pattern for getting there.** Several classes were unreachable from a
JVM test until the pure logic was split out. Follow the precedent rather than reaching for
Robolectric:

- `VideoStats` — was coupled to `SystemClock`; now takes the timestamp as a parameter.
- `GlRendererParser` — split from `MediaCodecHelper`, which cannot even load on a JVM because it
  initialises a static field from `Build.HARDWARE`.
- `StickCalibration` — split from `ProConController`, which needs a USB device.
- `FramePacingSelector` — split from `Game`, which needs an `Activity` and a `Display`; it returns
  a `Decision` and `Game` logs it, rather than logging from inside the decision.
- `ThreadLookup` — finds a native thread's ID by its name, for the performance hint session; split from
  `MediaCodecDecoderRenderer`.
- `DisplayModeLimit` — how wide a display mode a stream may choose; split from `Game`.
- `PresentationTimestamps` — the PTS clock choice and uniqueness bump, split from the submit
  path in `MediaCodecDecoderRenderer`; static methods so the hot path pays no dispatch.
- `HttpInterrupts` — was already pure apart from one log call; the caller logs instead.
- `KeyMapper` — was already pure.
- `TextKeyPlanner`, `ImeTextModel`, `ImePreview` — split from the IME path, which needs an
  `InputConnection`.
- `GameMenuLayout`, `BrowseMenuLayout` — the menus' state and row lists, split from the Activities
  that display them.
- `ControllerLedColor` — was already pure.
- `LaunchRetry` — the app launch stage's retry loop, split from `NvConnection`, which needs a host;
  it reports through an interface and `NvConnection` logs.
- `ConnectionSlot` — which connection may use moonlight-core, and who gives it back when the user leaves
  while it starts; split from `NvConnection`.
- `PendingLaunch` — how long a launch waits for Sunshine to drop the one before it; split from
  `NvConnection`.
- `PollSelection` — which of a host's addresses is used while all are being asked; split from
  `ComputerManagerService`.
- `ArrivalRetry` — whether a controller arrival the host could not take yet stays pending, and
  whether to log; split from `ControllerHandler`, which logs.
- `HostXmlNumbers` — the numeric fields of a host's XML replies; split from `NvHTTP` and returns an
  empty result, because `XmlPullParserException` cannot be constructed under the stubbed
  android.jar, so `NvHTTP` throws.
- `HostReplies` — the hexadecimal fields and the version in a host's replies, null if malformed, for the
  same reason; split from `PairingManager` and `NvHTTP`.
- `IdentityFiles` — reads and writes the client's certificate and key, and tells missing from unreadable;
  split from `AndroidCryptoProvider`.
- `TrackRestarts` — how often a dead audio track is replaced; split from `AndroidAudioRenderer`.
- `ControllerButtonKeys` — which keycodes `ControllerHandler` maps, so that the rest never waits in
  `TapQueue`; split from it.
- `TapQueue` — how long the release of a short button tap waits, and what waits behind it; split from
  `ControllerHandler`.
- `DeviceTable`, `PlayerSlots` — the attached controllers, readable from every thread that sends input,
  and which player numbers are taken; split from `ControllerHandler`.
- `UsbInputRecognition`, `RetakeLimit` — which of Android's input devices keep our USB drivers off a
  pad, and how often a pad that failed is claimed again; split from `UsbDriverService`.
- `PadMenu` — whether a USB-driven pad's report goes to the game, opens the stream menu or moves in it;
  split from `ControllerHandler`.
- `AxisState`, `StickMouse` — how hat and trigger axes combine with the keys that report the same
  thing, and the pointer speed of a pad used as a mouse; split from `ControllerHandler`.
- `HostShortcutNames` — when a host's launcher shortcut has to be written again; split from
  `ShortcutHelper`, which needs an `Activity`.
- `DecoderStallDetector` — when a decoder that still takes frames has gone silent; split from
  `MediaCodecDecoderRenderer`, which counts and logs it. Called once per frame on the submit thread,
  so it is a final class handed a timestamp the frame already carries.
- `InputBufferSizing` — how large an input buffer to ask for after a frame did not fit; split from
  `MediaCodecDecoderRenderer`, which restarts the codec.
- `RecoveryBudget` — how many decoder recoveries are allowed before an error is fatal; split from
  `MediaCodecDecoderRenderer`, which passes the time in.
- `DirectSubmit` — which decoders are fed from the network receive thread; split from
  `MediaCodecHelper`, which cannot load on a JVM.
- `HdrMetadataMemory` — what to remember of a host's HDR metadata for the next stream; `Game` loads
  and stores it.
- `SoftKeyboardFocus` — when the stream's window takes part in soft keyboard input; `Game` changes the
  window and asks for the keyboard.
- `KeyLocationTable` — the keyboard layout table and its bounds; split from `KeyboardTranslator`,
  which needs an `InputDevice` to ask. `KeyboardTranslator.toWindowsKey()` is static and tested too.

`SettingsTreeTest` and `JniExportsTest` are the two tests with no class behind them: they parse
source files as text. The first reads `res/xml` to guard the settings tree's shape. The second
compares moonlight-core's C glue with the Java `native` declarations, and checks the xow driver's
`JNI_OnLoad` and its `RegisterNatives` tables, names and descriptors, against the driver classes.
Both native libraries are built with `-fvisibility=hidden`, so a JNI function without `JNIEXPORT`
still builds, then throws `UnsatisfiedLinkError` on its first call. A table entry that drifts from
its Java declaration fails the whole xow load, and a missing one fails on the first call.
`app/build.gradle.kts` declares both source sets as test inputs. Without that, the guards would stay
up to date across an XML or C edit and silently not run.

`LimeLog` is backed by `android.util.Log`, so it is **not** safe to call from code under test: JVM
tests run against a stubbed `android.jar` whose methods throw `RuntimeException` unless
`testOptions.unitTests.returnDefaultValues` is set, and it is not set here. Keep the logic you
extract for testing free of `LimeLog` calls, as `VideoStats` and `KeyMapper` are.

**When extracted logic needs to log, the caller logs.** Do not reach for
`returnDefaultValues`; leaving it unset is what forces extracted logic to be genuinely free of
Android, and turning it on would let a test pass while silently calling framework methods that do
nothing. Moving the line out has been the better change every time it came up: `GlRendererParser`
logged the GPU model from a shared helper, so `MediaCodecHelper.initialize()` emitted the same line
three or four times, and now emits it once. `HttpInterrupts` logged interrupts from inside
`translate()`; `NvHTTP` now logs from inside the branch that only runs for an interrupt, so
"never log for a plain IO failure" is guaranteed by shape rather than asserted by a test.
`FramePacingSelector` logged a different line per branch, which is what a return value is for — it
now returns a `Decision` and `Game` formats it, so a test can assert the choice rather than a
string, and covering every constant covers every path.

**Assertions are disabled in tests** (`enableAssertions = false`), matching Android runtime
behaviour. Do not write a test that depends on an `assert` firing.

**What CI cannot verify, and why you should not try to make it.** Streaming latency is not
measurable on a GitHub runner: there is no hardware decoder, no host, no meaningful network, and
the APK targets `arm64-v8a`/`armeabi-v7a` while runners are x86_64 — the APK will not even run
on a hosted emulator. Do not propose emulator-based latency benchmarks, and do not add an x86
ABI to enable them. Real latency work happens on real hardware; `HARDWARE_TESTING.md` tracks it.

**Record hardware-dependent findings in `HARDWARE_TESTING.md`** rather than fixing them blind.
If a test reveals something whose correctness depends on how a device feels — stick response,
audio sync, decoder behaviour — document it there with the symptom to check, and leave the code
alone until someone can verify it.

CI runs unit tests as a job independent of the build, and reports APK size and DEX method count
against main (`scripts/apk-metrics.py`). Those two numbers are the only performance signal CI
can honestly provide; they move when the shrinker config or dependency tree changes.

---

## Profiling

Instrument new features through the existing surfaces rather than inventing new ones:

- **`VideoStats`** — per-window counters, summed into a session total. Add fields here for
  anything frame-related. Totals only, so windows remain summable; derive rates on demand.
- **`PerfOverlayListener`** — the on-screen overlay. Guard all formatting behind
  `isPerfOverlayVisible()`.
- **End-of-stream summary** — `RendererException` in `MediaCodecDecoderRenderer`, which is what
  surfaces in crash reports and bug reports.
- **`PerformanceHintManager`** (ADPF, API 31+) — `perfHintSession` reports actual work duration
  so the scheduler can pick frequencies. If you add work to the frame path, it belongs inside
  the measured window.

**Reading any of it back on the Homatics takes one step first.** The box ships with
`persist.log.tag=S`, which silences the whole main logcat buffer — not just this app. Even
`adb shell log -t TAG msg` from the shell lands nothing, and only a few whitelisted tags (HDMI,
audio policy) get through. `LimeLog` output is therefore invisible there by default, which reads
exactly like instrumentation that is not firing. Clear the property, then put it back:

```bash
adb shell setprop persist.log.tag '""'   # effective immediately, no reboot
adb shell setprop persist.log.tag S      # the shipped value
```

Crashes never reach the crash buffer on that box whatever the property says — `logcat -b crash`
is always empty. Read them from the dropbox, which keeps entries with timestamps, the package
version and how long the process had been up:

```bash
adb shell dumpsys dropbox --print data_app_crash
```

Its wireless-debugging port also moves between sessions. If `adb connect` is refused, try `:5555`
before concluding the box is down; `ping` settles whether it is actually up.

---

## Target hardware

Target: **Android TV devices** running Android 11 (API 30) or newer on ARM. Verified on two:
**NVIDIA Shield TV** (`arm64-v8a`, Android 11 / API 30) and **Homatics Box R 4K**
(`armeabi-v7a`, Android 14 — 32-bit userspace despite a 64-bit Amlogic S905X4). Other boxes
(Amlogic, MediaTek, Realtek, Broadcom, HiSilicon, Qualcomm, Amazon's Fire TV builds, Sony
Bravia, Chromecast with Google TV) are in scope even though none is on hand. Both ABIs are
required; neither can be dropped. There is no x86 consumer, and every Android 11+ TV box is
ARMv8 silicon even when its userspace is 32-bit.

Out of scope, and the only things "delete rather than preserve" below applies to: phones,
tablets, handhelds, emulators, ChromeOS and x86.

The Shield TV sitting at API 30 is why `minSdk` is 30, and it means **an API-gated feature often
reaches only some devices**. State which when you add one, and make sure it degrades cleanly on
API 30: `PerformanceHintManager` (API 31) is the existing example — it helps the Homatics and
does nothing on the Shield.

- `minSdk 30`, `compileSdk 37.2` (`compileSdk = 37` plus `compileSdkMinor = 2`), `targetSdk 34`.
- `targetSdk` is **deliberately** behind `compileSdk`: API 35 force-enables edge-to-edge and
  changes insets handling, which collides with `Game`'s immersive-mode code for no benefit to a
  fullscreen streaming client. Do not "fix" this.

Because `minSdk` is 30, **delete rather than preserve**: `Build.VERSION.SDK_INT` checks below
API 30, support-library fallbacks, and workarounds for the out-of-scope form factors above.
Upstream Moonlight supports a far wider range; code inherited from it is routinely dead here.

Keep device quirk entries in `MediaCodecHelper` and the controller-model quirks in
`ControllerHandler` unless you can show the hardware is out of scope by the definition above —
a Bravia or Fire TV decoder entry is live even though neither verified box has one, and a
DualShock 4 scancode map is live because that pad can pair with any box. Each one traces back to
hardware that misbehaved, and removing one without a device to test on is how regressions get
reintroduced.

---

## Modernisation

Source and target level are **Java 25**. In use so far: `var` (`UsbDriverService`,
`XboxWirelessDongle`), records (`TextKeyPlanner`, `BrowseMenuLayout`, `GameMenu.MenuOption`,
`ComputerDetails.AddressTuple` and others), switch expressions (`BrowseState`, `KeyboardTranslator`,
`PreferenceConfiguration` and others), pattern-matching `instanceof` (`UsbDriverService`, `NvHTTP`,
`CachedAppAssetLoader`) and one sealed interface (`TextKeyPlanner.Step`). Text blocks appear
nowhere yet. Nothing is known to be broken.

A construct's first use is also its first test of the toolchain, so build and run the tests
before relying on one widely. Records rely on D8 desugaring below API 33 and ship in a release
build, so that path is exercised. No record is on a per-frame path, and nothing has verified their
behaviour on the Shield at API 30 beyond the app running.

Most of this codebase is inherited from upstream Moonlight and written in a much older style.
Modernise what you touch, where it makes the code clearer:

- Replace `if`/`else if` chains over a single value with switch expressions.
- Replace `instanceof` followed by a cast with pattern matching.
- Use `var` where the initialiser already names the type, as `XboxWirelessDongle` does.
- Consider records for the small value holders that are currently mutable field bags — but not
  for anything on a per-frame path, where `VideoStats`-style mutable accumulation is deliberate.

Do **not** do sweeping unrelated rewrites. Modernise the code your change already touches, so
the diff stays reviewable and a regression stays attributable. If a file needs a broader cleanup,
that is its own commit.

`app/src/main/jni/` is vendored C from submodules — do not modernise or reformat it.

**Deprecation warnings fail the build.** `app/build.gradle.kts` compiles with `-Xlint:deprecation
-Werror`. Without them javac prints only a one-line note, and the build cache hides even that, so
about 200 had accumulated unseen. When a call you add or touch is deprecated:

- If the replacement exists at API 30, use it.
- If it guards behaviour only a phone can reach (display cutouts, navigation bars, Battery
  Saver refresh caps), delete it. Both boxes are televisions.
- If the replacement is newer than API 30, or behaves differently in a way neither box has been
  checked for, keep the old call. Put it in the smallest method that covers it, annotate that
  method with `@SuppressWarnings("deprecation")`, and say in its comment why and what would let
  it go. `HdrSupport` and `UiHelper.layOutUnderSystemBars()` are the pattern. Do not fork the code
  by API level only to silence a warning: the Shield needs the old call anyway, and two paths
  double the hardware checks.

Do not suppress deprecation for a whole class. The exceptions are `StreamSettings` and
`SeekBarPreference`, which are built on `android.preference` and `android.app.Fragment` by choice.
Both are deprecated but still in the platform at API 37. The AndroidX preference library was
considered and declined: it adds a dependency and a second fragment stack, and no user on either
box would see a difference. Revisit that only if a platform release removes them.

---

## Dependencies

Renovate manages `gradle`, `gradle-wrapper` and `github-actions` updates and opens its own PRs. Do
not hand-bump routinely — let Renovate propose it so CI validates the change in isolation. Major
version bumps of the test framework or build plugins in particular belong in their own PR.

It also proposes the four native submodules (`git-submodules`), but never automerges them, which
`.github/renovate.json` enforces over the shared preset's digest and minor automerge. A green
build says only that the patches still apply and the code compiles; the per-packet receive path
and the crypto need the hardware checks in `HARDWARE_TESTING.md`, and a `moonlight-common-c` bump
needs the same upstream review as any other. libusb and TF-PSA-Crypto follow release tags, which
Renovate reads from the `branch` line in `.gitmodules`: keep that line equal to the checked-out
tag when moving either by hand. TF-PSA-Crypto, the crypto half of Mbed TLS 4.1, is held to the 1.1
LTS line, and its bumps fail to build until the generated files are refreshed
(`moonlight-core/Build.txt`). mini-sps-patcher has no tags, so its latest
commit is proposed; stream H.264 on both boxes before merging one.

The JDK, NDK and `compileSdk` have no Renovate datasource and are bumped by hand.

Do bump by hand when a version is blocking work, and say why in the commit.
