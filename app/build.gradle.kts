import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    alias(libs.plugins.android.application)
    // Coverage for the JVM unit tests only. This instruments the test JVM's copy of the
    // classes; it does not touch the APK. See the jacoco block below.
    jacoco
}

// Build identity. The version is the highest v* tag in the clone - releasing is tagging - and
// the label under the settings list adds the commit, "-dirty" for uncommitted changes to
// tracked files (the carried native patches do not count: .gitmodules sets ignore = dirty on
// that submodule). Read with providers.exec rather than ProcessBuilder or Runtime.exec, so the
// configuration cache records git's output as a configuration input: Gradle re-runs these git
// commands on every build and only reuses the cached configuration when their output is unchanged.
// A new tag, a new commit or a dirty tree therefore reconfigures and relabels the build rather
// than leaving a stale label in the APK. Any other way of running git here would break that.
fun gitOutput(vararg args: String): String =
    providers.exec {
        workingDir = rootProject.projectDir
        commandLine(listOf("git") + args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()

val highestTag = gitOutput("tag", "--list", "v[0-9]*", "--sort=-v:refname").lines().firstOrNull { it.isNotEmpty() } ?: ""
val versionFromTag = Regex("""^v(\d+(?:\.\d+)*)""").find(highestTag)?.groupValues?.get(1)
    // A one-commit clone has no tags. Fail rather than put a guessed version on a device.
    ?: throw GradleException("No v* tag in this clone; run: git fetch --depth=1 origin '+refs/tags/v*:refs/tags/v*'")
val buildLabel = "$versionFromTag (${gitOutput("describe", "--always", "--dirty", "--abbrev=7", "--exclude=*")})"

// The JDK version and vendor from gradle/gradle-daemon-jvm.properties, read once in the root
// build.gradle.kts; see the comment there.
val javaVersion = rootProject.extra["javaVersion"] as Int
val javaVendor = rootProject.extra["javaVendor"] as JvmVendorSpec

android {
    // Pinned so every build produces identical native binaries; the NDK is not source
    // compatible across major versions. Renovate does not read this line, so it is bumped by
    // hand. Keep it on a version the GitHub runner image ships, or every CI build downloads
    // the NDK first.
    ndkVersion = "30.0.16248370"

    // Android 17 QPR2 (platform 37.2): the newest stable SDK. It changes only which APIs and
    // lint checks the compiler sees; runtime behaviour follows targetSdk below. Like the NDK,
    // Renovate does not move it, and the GitHub runner image ships this platform.
    compileSdk = 37
    compileSdkMinor = 2

    namespace = "com.limelight"

    defaultConfig {
        applicationId = "com.limelight"

        minSdk = 30
        // Deliberately behind compileSdk. API 35 force-enables edge-to-edge and changes
        // insets handling, which collides with Game's immersive-mode code for no benefit to
        // a fullscreen streaming client. Lint's OldTargetApi is suppressed in lint.xml.
        targetSdk = 34

        // versionCode stays by hand: Android needs it integer and monotonic, and a tag is neither.
        versionName = versionFromTag
        versionCode = 314

        // Generate native debug symbols to allow Google Play to symbolicate our native crashes
        ndk.debugSymbolLevel = "FULL"

        // Both ARM ABIs are required by the target hardware and neither can be dropped:
        // arm64-v8a for the NVIDIA Shield TV, armeabi-v7a for the Homatics Box R 4K, which
        // runs a 32-bit userspace despite its 64-bit Amlogic S905X4. x86/x86_64 have no
        // consumer, since no Android TV box or phone is x86.
        ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }

    buildFeatures {
        // BuildConfig.DEBUG gates verbose diagnostics; resValues supplies the per-build-type app
        // label. Both are off by default in AGP 8+, so they have to be asked for.
        buildConfig = true
        resValues = true
    }

    compileOptions {
        // Explicit so the build does not depend on the platform default encoding
        encoding = "UTF-8"
        sourceCompatibility = JavaVersion.toVersion(javaVersion)
        targetCompatibility = JavaVersion.toVersion(javaVersion)
    }

    lint {
        // Non-English locales were removed from this fork, so every string is 'missing' a
        // translation by definition.
        disable += "MissingTranslation"
        lintConfig = file("lint.xml")
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()

            // Gradle turns assertions on for test JVMs by default. Android disables them at
            // runtime, so leaving them on would let a test fail on a constraint that never
            // holds in production. Tests should see the same semantics the app does - which
            // also means an `assert` in main source is dead code, and belongs in a real check
            // or nowhere.
            it.enableAssertions = false

            it.testLogging {
                events(TestLogEvent.FAILED)
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
    }

    packaging {
        resources {
            // BouncyCastle ships these in every one of its jars
            excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
        }
    }

    bundle {
        language {
            // Avoid splitting by language, since we allow users
            // to manually switch language in settings.
            enableSplit = false
        }
        density {
            // FIXME: This should not be necessary but we get
            // weird crashes due to missing drawable resources
            // when this split is enabled.
            enableSplit = false
        }
    }

    buildTypes {
        debug {
            // Suffixed so a debug build installs alongside a release one
            applicationIdSuffix = ".debug"
            resValue("string", "app_label", "Moonlight (Debug)")
            resValue("string", "build_label", "$buildLabel debug")

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        release {
            // To whomever is releasing/using an APK in release mode with
            // Moonlight's official application ID, please stop. I see every
            // single one of your crashes in my Play Console and it makes
            // Moonlight's reliability look worse and makes it more difficult
            // to distinguish real crashes from your crashy VR app. Seriously,
            // 44 of the *same* native crash in 72 hours and a few each of
            // several other crashes.
            //
            // This is technically not your fault. I would have hoped Google
            // would validate the signature of the APK before attributing
            // the crash to it. I asked their Play Store support about this
            // and they said they don't and don't have plans to, so that sucks.
            //
            // In any case, it's bad form to release an APK using someone
            // else's application ID. There is no legitimate reason, that
            // anyone would need to comment out the following line, except me
            // when I release an official signed Moonlight build. If you feel
            // like doing so would solve something, I can tell you it will not.
            // You can't upgrade an app while retaining data without having the
            // same signature as the official version. Nor can you post it on
            // the Play Store, since that application ID is already taken.
            // Reputable APK hosting websites similarly validate the signature
            // is consistent with the Play Store and won't allow an APK that
            // isn't signed the same as the original.
            //
            // I wish any and all people using Moonlight as the basis of other
            // cool projects the best of luck with their efforts. All I ask
            // is to please change the applicationId before you publish.
            //
            // TL;DR: Leave the following line alone!
            applicationIdSuffix = ".unofficial"
            resValue("string", "app_label", "Moonlight")
            resValue("string", "build_label", buildLabel)

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // ndk-build rather than CMake: libusb ships only Android.mk files for Android, and this project's
    // own cover moonlight-common-c and TF-PSA-Crypto. Gradle takes one native build system per module.
    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }
}

// Compile with the JDK version and vendor named in gradle/gradle-daemon-jvm.properties. The daemon already runs on it,
// so this resolves to the same install and downloads nothing; it is set anyway so the compiler
// never depends on which JVM happens to host the daemon. It is 25 because that is the current LTS:
// 26 was a six-month release whose updates stopped when 27 shipped, and no language feature from
// it is used here, so staying on it bought nothing and meant a JDK bump every six months. 26 is
// also the newest JDK whose class files (major version 70) Android Lint can read: JDK 27 output
// makes lint log "Unsupported class file major version 71" for every class and still exit green
// with its bytecode checks skipped, so a bump past 26 needs that re-checked, not just a green CI run.
java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(javaVersion)
        vendor = javaVendor
    }
}

// Deprecation warnings fail the build. javac only prints a one-line "uses or overrides a
// deprecated API" note without -Xlint:deprecation, and the build cache replays a cached compile
// without printing even that, so new deprecated calls went unseen until 200 had built up. A
// deprecation that cannot be acted on for one of the two boxes (the Shield is API 30, so a
// replacement added in 31-33 does not reach it) goes in a small @SuppressWarnings helper with the
// reason, as HdrSupport and UiHelper.layOutUnderSystemBars() do; android.preference and
// android.app.Fragment are suppressed class-wide in the settings screen by choice (StreamSettings).
// -Werror applies to every warning javac emits by default, not only deprecation, which is
// intended: there are none today and a new one should be looked at, not scrolled past.
tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Werror"))
}

// SettingsTreeTest reads res/xml straight from the source tree, which Gradle cannot infer. Without
// this the test task stays up to date across a preference XML edit and the guard silently does not
// run - which is the one failure mode a guard must not have.
//
// JniExportsTest does the same with moonlight-core's JNI glue and the xow driver's JNI_OnLoad and
// registration tables. The Java side needs no entry: its native declarations compile into the
// classes already on the test classpath.
tasks.withType<Test>().configureEach {
    inputs.dir("src/main/res/xml")
        .withPropertyName("preferenceXml")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        fileTree("src/main/jni/moonlight-core") { include("*.c") },
        "src/main/jni/xow_driver/xow_driver_jni.cpp",
    )
        .withPropertyName("jniGlue")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// 0.8.14 is the first release with official support for class file major version 69, which is
// what the JDK 25 toolchain above emits; 0.8.13 only read it experimentally, and older versions
// fail instrumentation outright.
jacoco {
    toolVersion = "0.8.16"
}

// Reports coverage of the debug unit tests. Deliberately not wired into `check`, and with no
// minimum threshold: the baseline is near zero, so a threshold would either be set so low it
// asserts nothing or would fail every build. Add one via jacocoTestCoverageVerification once
// the covered set has stabilised.
tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Generates a coverage report for the debug unit tests."

    // Named exactly rather than found by scanning the build directory. A fileTree over
    // layout.buildDirectory makes Gradle treat every task that writes anywhere under app/build
    // as an undeclared dependency of this one, which fails validation as soon as this task
    // shares a build with assembleRelease.
    executionData.from(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))
    sourceDirectories.from(files("src/main/java"))
    classDirectories.from(
        fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) {
            // Generated types only. Everything hand-written stays in the denominator, including
            // the Activities that no JVM test can reach - the report is meant to show where the
            // gaps are, not to flatter the percentage.
            exclude("**/R.class", "**/R\$*.class", "**/BuildConfig.class")
        },
    )

    reports {
        xml.required = true
        html.required = true
    }
}

// Upstream fixes we depend on that have not merged yet are carried as patches against the
// native submodules rather than by forking them. They have to land before ndk-build compiles
// those sources, so this hangs off preBuild. See scripts/apply-native-patches.py for the
// mechanism, and patches/ for what is currently carried and why.
//
// Deliberately has no declared outputs, so it runs every build: the script is idempotent and
// costs a `git apply --reverse --check`, and a submodule reset between builds has to be
// noticed rather than skipped as up to date.
tasks.register<Exec>("applyNativePatches") {
    description = "Applies carried upstream patches to native submodules."
    group = "build setup"

    workingDir = rootProject.projectDir
    commandLine("python3", "scripts/apply-native-patches.py")

    inputs.files(rootProject.fileTree("patches") { include("**/*.patch") })
        .withPropertyName("carriedPatches")
}

tasks.named("preBuild") {
    dependsOn("applyNativePatches")
}

dependencies {
    // Unit tests run on the JVM, not a device. Nothing here reaches the APK: testImplementation
    // is not on the app's runtime classpath and src/test is not compiled into any variant.
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)

    // BouncyCastle, not the platform crypto: pairing needs certificate generation and signing
    // primitives that Android's providers do not expose.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    // jcodec is used only to parse and rewrite H.264 SPS for the decoder bitstream fixups
    implementation(libs.jcodec)
    implementation(libs.okhttp)
    // Battery and connection state for SHIELD controllers, which Android does not report
    implementation(libs.shield.controller.extensions)
}
