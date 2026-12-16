LOCAL_PATH := $(call my-dir)
SUB_PROJECTS := $(call all-subdir-makefiles)

# libusb is linked statically into libxow-driver.so, its only consumer, rather than shipped as its
# own libusb1.0.so. Upstream's libusb.mk only knows how to build a shared library, so for the
# length of its include BUILD_SHARED_LIBRARY names libusb-static.mk, which builds a static one.
# That keeps upstream's file the single source of truth for libusb's sources, flags and config.h
# path: a libusb release that adds or renames a source needs nothing here, where a hand-copied list
# would drift.
#
# Static, every libusb symbol becomes local to libxow-driver.so (its Android.mk passes
# --exclude-libs,ALL), so --gc-sections drops whatever the driver cannot reach - it calls 22 of
# libusb's 104 API functions - the app loads one library fewer, and the driver's calls into libusb - one or more per USB
# transfer - are direct branches instead of PLT calls into another library. Measured on stripped
# release builds: libxow-driver.so plus libusb1.0.so came to 311,464 bytes on arm64-v8a and 220,548
# on armeabi-v7a, and the combined library is 268,088 and 193,012.
#
# The module keeps upstream's name, libusb1.0, which xow_driver/Android.mk lists in
# LOCAL_STATIC_LIBRARIES. If upstream renames it, that reference fails to resolve and ndk-build
# stops, naming it.
#
# libusb is LGPL-2.1-or-later. Linking it statically into this GPL-3.0 app is permitted (LGPL-2.1
# section 3 allows its code to be used under the GPL), and its source is published with this
# repository's, as the pinned submodule.
moonlight_build_shared_library := $(BUILD_SHARED_LIBRARY)
BUILD_SHARED_LIBRARY := $(LOCAL_PATH)/libusb-static.mk
include $(LOCAL_PATH)/libusb/android/jni/libusb.mk
BUILD_SHARED_LIBRARY := $(moonlight_build_shared_library)

include $(SUB_PROJECTS)
