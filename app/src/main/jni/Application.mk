# Application.mk for Moonlight

# Our minimum version is Android 11
APP_PLATFORM := android-30

# We support 16KB pages
APP_SUPPORT_FLEXIBLE_PAGE_SIZES := true

# NB: APP_ABI is deliberately not set here. AGP passes its own APP_ABI on the
# ndk-build command line from defaultConfig.ndk.abiFilters, which silently
# overrides anything set in this file. The ABI list lives in app/build.gradle.kts.

APP_STL := c++_static

# Build for speed on both ABIs. ndk-build's release defaults differ: arm64-v8a gets -O2, but
# armeabi-v7a gets -Oz, minimum size (build/core/toolchains/arm-linux-androideabi-clang/setup.mk in
# NDK 30). So on the Homatics everything that runs per packet - RTP reassembly, Reed-Solomon, ENet,
# AES-GCM, the AAudio renderer - was optimised for size. APP_CFLAGS comes after those defaults on the
# command line, and clang obeys the last -O it sees.
#
# Thumb stays. Its denser code suits the in-order Cortex-A55, and nobody has measured ARM mode there.
# Debug builds keep the NDK's -O0, so a debugger still lines up with the source.
#
# As with every flag, ndk-build does not notice this line changing. Run ./gradlew clean first.
ifneq ($(NDK_DEBUG),1)
APP_CFLAGS := -O2
endif
