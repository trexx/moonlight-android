# Android.mk for xbox wireless driver
LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE    := xow-driver
LOCAL_SRC_FILES := \
    xow_driver_jni.cpp \
    dongle/firmware.cpp \
    dongle/usb.cpp \
    dongle/mt76.cpp \
    dongle/dongle.cpp \
    wired/usb_wired.cpp \
    wired/wired.cpp \
    utils/log.cpp \
    utils/crypto.cpp \
    controller/controller.cpp \
    controller/gip.cpp

# LIBUSB_ROOT_ABS is the libusb submodule's root, set by its libusb.mk, so <libusb/libusb.h>
# resolves. libusb is linked statically; ../Android.mk explains how and why.
LOCAL_C_INCLUDES := $(LOCAL_PATH) $(LIBUSB_ROOT_ABS)
LOCAL_STATIC_LIBRARIES += libusb1.0
LOCAL_LDLIBS    := -llog

# Export JNI_OnLoad and nothing else. It is the only symbol Java needs: it binds the twenty entry
# points with RegisterNatives (see UPSTREAM.md), so none of them is looked up by name.
#
# This is the only C++ module in the project, so APP_STL is c++_static and libc++ and libc++abi are
# linked in here, as is libusb. Without these flags the driver's own classes and every libc++
# symbol it pulled in were exported - 907 symbols on arm64-v8a and 1009 on armeabi-v7a - and an
# exported symbol is a GC root, so the --gc-sections the NDK passes for release builds could drop
# none of them. An earlier note here recorded that adding the section flags changed the size by 0
# bytes and blamed libc++'s locale machinery; the exports were the actual reason.
#   -fvisibility=hidden          hides the driver's own functions and data.
#   -fvisibility-inlines-hidden  also hides inline member functions and template instantiations,
#                                which -fvisibility=hidden alone leaves for the header that declares
#                                them to decide; that is most of what libc++ instantiates here.
#   --exclude-libs,ALL           hides what comes from static libraries: libc++, libc++abi and
#                                libusb.
# JNI_OnLoad is declared JNIEXPORT, which the NDK's jni.h defines as visibility("default"), so it
# stays exported; JniExportsTest fails if that marker is lost. Without it System.loadLibrary would
# still succeed, but no native would be registered, and the first call into the driver would throw
# UnsatisfiedLinkError.
#
# Exceptions and RTTI are unaffected: everything that throws or catches here (Mt76Exception, the
# libusb error paths in usb.cpp) is in this one library along with its own copy of libc++abi, so
# no type_info has to match across a library boundary.
#
# Measured on stripped release builds, hiding alone took libxow-driver.so from 385,536 to 209,096
# bytes on arm64-v8a and from 283,852 to 152,808 on armeabi-v7a, before libusb was linked in. Calls
# within the driver, including the per-packet input and audio paths, now branch directly instead
# of going through the PLT. That saves a few instructions per call; it was not measured on a box.
#
# ndk-build does not track compiler flags: after changing these locally, delete
# app/build/intermediates/cxx or an incremental build relinks the old objects. CI builds clean.
LOCAL_CFLAGS += -fvisibility=hidden -fvisibility-inlines-hidden
LOCAL_LDFLAGS += -Wl,--exclude-libs,ALL

ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -D_DEBUG
endif
include $(BUILD_SHARED_LIBRARY)


