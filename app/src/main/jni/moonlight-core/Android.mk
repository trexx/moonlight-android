# Android.mk for moonlight-core and binding
MY_LOCAL_PATH := $(call my-dir)

include $(call all-subdir-makefiles)

LOCAL_PATH := $(MY_LOCAL_PATH)

# TF-PSA-Crypto, the crypto half of Mbed TLS 4.1, provides the symmetric crypto for
# moonlight-common-c. Every source directory is compiled whole because every file is
# guarded by a feature macro, so the trimmed config in moonlight_mbedtls_config.h
# reduces the unused ones to empty objects. Upstream's own build is CMake only and
# generates a few of the files as it goes; tf-psa-crypto-generated/ holds those, copied
# from the release tarball. Build.txt says how to refresh them.
include $(CLEAR_VARS)
LOCAL_MODULE    := tfpsacrypto
TF_PSA_CRYPTO_SRC_DIRS := tf-psa-crypto/core \
                          tf-psa-crypto/drivers/builtin/src \
                          tf-psa-crypto/extras \
                          tf-psa-crypto/platform \
                          tf-psa-crypto/utilities \
                          tf-psa-crypto-generated \

LOCAL_SRC_FILES := $(foreach dir,$(TF_PSA_CRYPTO_SRC_DIRS),$(patsubst $(LOCAL_PATH)/%,%,$(wildcard $(LOCAL_PATH)/$(dir)/*.c)))
LOCAL_EXPORT_C_INCLUDES := $(LOCAL_PATH)/tf-psa-crypto/include \
                           $(LOCAL_PATH)/tf-psa-crypto/drivers/builtin/include \

LOCAL_C_INCLUDES := $(LOCAL_PATH) \
                    $(LOCAL_EXPORT_C_INCLUDES) \
                    $(LOCAL_PATH)/tf-psa-crypto/dispatch \
                    $(addprefix $(LOCAL_PATH)/,$(TF_PSA_CRYPTO_SRC_DIRS)) \

LOCAL_EXPORT_CFLAGS := -DTF_PSA_CRYPTO_CONFIG_FILE=\"moonlight_mbedtls_config.h\"
LOCAL_CFLAGS := $(LOCAL_EXPORT_CFLAGS) -ffunction-sections -fdata-sections

# The config asks for MBEDTLS_AESCE_C on both ABIs, but aesce.c gates its whole body on
# MBEDTLS_ARCH_IS_ARMV8_A, which build_info.h derives from __ARM_ARCH >= 8. The NDK compiles
# armeabi-v7a as armv7-a, so on that ABI the file reduced to a 684-byte stub with no crypto
# instructions in it at all, and both AES and GHASH fell back to table lookups. Measured
# cost of that on a 1392-byte video packet: 36,933 ns against 6,683 ns once the extensions
# are compiled in, and 3,247 ns against 729 ns on a 240-byte audio packet. Per packet, on
# the receive threads.
#
# The only 32-bit consumer is the Homatics Box R 4K, whose Amlogic S905X4 is an ARMv8-A
# Cortex-A55 running a 32-bit userspace - the instructions are in the silicon and were simply
# not being emitted. Raising -march for this module is what makes them reachable; the flag is
# scoped to this module and deliberately kept out of LOCAL_EXPORT_CFLAGS so moonlight-core, enet
# and nanors stay at the ABI default.
#
# Safe to dispatch: aesce.c checks getauxval(AT_HWCAP2) & HWCAP2_AES at runtime and uses the
# table path when the CPU lacks the extension. What is *not* runtime-guarded is that clang may
# now emit ARMv8-A baseline instructions anywhere in the module, so this library would fault on a
# genuine ARMv7 CPU. There is no such device in scope; revisit this line if one is ever added.
#
# +crypto is not needed on the command line - aesce.c pushes target("aes") on its own
# functions. Requires clang >= 11 for 32-bit per psa/crypto_config.h; the pinned NDK has 21.
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
LOCAL_CFLAGS += -march=armv8-a
endif
LOCAL_BRANCH_PROTECTION := standard
include $(BUILD_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE    := moonlight-core

# moonlight-common-c sources are listed by hand rather than globbed, because three of them are
# deliberately left out:
#   Pairing.c          - host pairing in C (upstream 81cdfa0). Its crypto is implemented only for
#                        OpenSSL; under USE_MBEDTLS every pairing primitive in PlatformCrypto.c is a
#                        stub returning failure, so it could not work here. Pairing stays in Java.
#                        Nothing else in the library references it.
#   SimpleStun.c       - STUN, which this fork removed along with remote-network discovery.
#   RecorderCallbacks.c - a debugging aid for recording streams, unused by any client.
#   enet/win32.c       - ENet's Windows backend. Its whole body is under #if defined(_WIN32), so it
#                        compiled to an empty object; listing it only cost a compiler invocation.
# ConnectionTester.c stays even though LiTestClientConnectivity is never called: the three port-flag
# helpers Java uses to explain a failed connection (getPortFlagsFromStage and friends in simplejni.c)
# live in the same file. The unused function is dropped at link time instead - see the visibility
# comment below.
# VideoFormats.c is required: since upstream b4ee1ce the SDP and RTSP code negotiate the codec
# through it, and leaving it out is a link error rather than a missing feature.
LOCAL_SRC_FILES := moonlight-common-c/src/AudioStream.c \
                   moonlight-common-c/src/ByteBuffer.c \
                   moonlight-common-c/src/Connection.c \
                   moonlight-common-c/src/ConnectionTester.c \
                   moonlight-common-c/src/ControlStream.c \
                   moonlight-common-c/src/FakeCallbacks.c \
                   moonlight-common-c/src/InputStream.c \
                   moonlight-common-c/src/LinkedBlockingQueue.c \
                   moonlight-common-c/src/Misc.c \
                   moonlight-common-c/src/Platform.c \
                   moonlight-common-c/src/PlatformCrypto.c \
                   moonlight-common-c/src/PlatformSockets.c \
                   moonlight-common-c/src/RtpAudioQueue.c \
                   moonlight-common-c/src/RtpVideoQueue.c \
                   moonlight-common-c/src/RtspConnection.c \
                   moonlight-common-c/src/RtspParser.c \
                   moonlight-common-c/src/SdpGenerator.c \
                   moonlight-common-c/src/VideoDepacketizer.c \
                   moonlight-common-c/src/VideoFormats.c \
                   moonlight-common-c/src/VideoStream.c \
                   moonlight-common-c/nanors/rs.c \
                   moonlight-common-c/nanors/deps/obl/oblas_common.c \
                   moonlight-common-c/nanors/deps/obl/oblas_lite.c \
                   moonlight-common-c/enet/callbacks.c \
                   moonlight-common-c/enet/compress.c \
                   moonlight-common-c/enet/host.c \
                   moonlight-common-c/enet/list.c \
                   moonlight-common-c/enet/packet.c \
                   moonlight-common-c/enet/peer.c \
                   moonlight-common-c/enet/protocol.c \
                   moonlight-common-c/enet/unix.c \
                   mini-sps-patcher/sps_patcher.c \
                   mini-sps-patcher/h264bitstream/h264_nal.c \
                   mini-sps-patcher/h264bitstream/h264_stream.c \
                   simplejni.c \
                   callbacks.c \
                   minisdl.c \
                   aaudio_renderer.c \


LOCAL_C_INCLUDES := $(LOCAL_PATH)/moonlight-common-c/enet/include \
                    $(LOCAL_PATH)/moonlight-common-c/nanors \
                    $(LOCAL_PATH)/moonlight-common-c/nanors/deps \
                    $(LOCAL_PATH)/moonlight-common-c/nanors/deps/obl \
                    $(LOCAL_PATH)/moonlight-common-c/src \
                    $(LOCAL_PATH)/mini-sps-patcher \

LOCAL_CFLAGS := -DHAS_SOCKLEN_T=1 -DLC_ANDROID -DHAVE_CLOCK_GETTIME=1 -DUSE_MBEDTLS

# Export the JNI entry points and nothing else. Without this every global function and variable in
# the module landed in the dynamic symbol table - 357 besides the JNI functions as of common-c
# 10f876b, nearly all of them common-c, enet and nanors, the rest the glue's own Bridge* and SDL_*
# helpers - and an exported symbol is a GC root, so release builds' --gc-sections (the NDK adds
# it whenever APP_OPTIM is release, alongside -ffunction-sections) could drop none of them. Hidden,
# the linker removes whatever the JNI functions cannot reach: LiTestClientConnectivity, the
# pairing and key-generation stubs in PlatformCrypto.c (PltGenerateRsaPrivateKey, PltSignData and
# the rest, whose only caller was Pairing.c), LiPollNextVideoFrame, and input senders Java has no
# binding for, such as LiSendPenEvent. Measured on the stripped release library: 460,344 to
# 408,304 bytes on arm64-v8a, 344,124 to 308,424 on armeabi-v7a, and the dynamic symbol table
# down from 390 entries to the 33 JNI functions there were at the time.
#
# Safe because every JNI function is declared JNIEXPORT, which the NDK's jni.h defines as
# visibility("default"), and nothing else loads this library: there is no JNI_OnLoad and no
# RegisterNatives, Java resolves the Java_* names directly, and no other module dlsym()s into it.
# A new native method that omits JNIEXPORT fails at its first call with UnsatisfiedLinkError, which
# is loud, not silent.
#
# What this cannot remove is code that is dead only at runtime. common-c's decoder thread (used when
# a decoder lacks CAPABILITY_DIRECT_SUBMIT) is started from a branch of a function the stream does
# call, and MediaCodecDecoderRenderer decides direct submit per decoder at runtime, so the thread
# and the LiWaitForNextVideoFrame / LiCompleteVideoFrame pair it drives all stay. Removing them
# would mean patching common-c's source, which this file avoids.
#
# ndk-build does not track compiler flags, so after changing this line locally an incremental build
# relinks the old objects and appears to do nothing. Delete app/build/intermediates/cxx first. CI
# always builds from clean.
#
# Latency: calls between common-c functions no longer go through the PLT, because a hidden symbol
# cannot be interposed and the compiler emits a direct branch. That covers the per-packet receive
# path (RtpvAddPacket, the depacketizer and the Plt* lock wrappers): after this change the PLT holds
# only libc, liblog and AAudio imports. It is a few instructions per call and was not measured on a
# box; it can only make those paths shorter.
LOCAL_CFLAGS += -fvisibility=hidden

LOCAL_LDLIBS := -llog -laaudio

# Trace markers are debug-only, so both halves are gated together: the define that makes the
# ML_TRACE_* macros expand to ATrace calls, and libandroid, which is where those calls live.
# AGP passes NDK_DEBUG=1 for debuggable variants and 0 otherwise, so a release build neither
# compiles a marker nor takes on the library dependency. See profiling.h.
#
# common-c's own LC_DEBUG is deliberately not defined here, although upstream defines it for debug
# builds. It turns on a self-test of the FEC code: for every video frame that carries parity, the
# receive thread waits for one packet more than it needs, throws a packet away and rebuilds it. All
# of that lands between a frame's first packet and its hand-over to the decoder, so the debug build,
# the only one that records latency percentiles, was measuring the test along with the stream.
#
# Define it by hand when working on common-c itself. It also enables common-c's assertions, its
# leak counters and a log line with the granted receive buffer size.
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DMOONLIGHT_PROFILING
LOCAL_LDLIBS += -landroid
endif

LOCAL_STATIC_LIBRARIES := libopus tfpsacrypto cpufeatures
LOCAL_LDFLAGS += -Wl,--exclude-libs,ALL

LOCAL_BRANCH_PROTECTION := standard

include $(BUILD_SHARED_LIBRARY)

$(call import-module,android/cpufeatures)