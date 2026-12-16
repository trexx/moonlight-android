# Stands in for BUILD_SHARED_LIBRARY while upstream's libusb.mk is included; see Android.mk.
#
# libusb.mk asks for -llog, for libusb's Android log calls. A static library cannot carry a link
# flag, and ndk-build warns on every build that it ignores one, so it is cleared here. The calls
# still resolve: xow_driver/Android.mk, which libusb is linked into, links -llog itself.
LOCAL_LDLIBS :=
include $(BUILD_STATIC_LIBRARY)
