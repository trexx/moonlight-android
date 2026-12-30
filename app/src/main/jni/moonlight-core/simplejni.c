// Thin JNI wrappers over moonlight-common-c's client API.
//
// Everything here is a direct forward from a MoonBridge native method to the matching Li* function,
// with no logic of its own - the input path calls these per event, so anything more would be
// overhead on the hot path.
//
// There are two exceptions. guessControllerType() maps a USB VID/PID onto a controller type using
// SDL's controller database (vendored as controller_list.h). That lets the host show the right
// button glyphs for a pad we are driving ourselves. patchH264Sps() rewrites an H.264 SPS with
// mini-sps-patcher, once per SPS and never per frame.

#include <Limelight.h>

#include <jni.h>
#include <android/log.h>

#include <arpa/inet.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "minisdl.h"
#include "controller_type.h"
#include "controller_list.h"
#include <sps_patcher.h>

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMouseMove(JNIEnv *env, jclass clazz, jshort deltaX, jshort deltaY) {
    LiSendMouseMoveEvent(deltaX, deltaY);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMousePosition(JNIEnv *env, jclass clazz,
        jshort x, jshort y, jshort referenceWidth, jshort referenceHeight) {
    LiSendMousePositionEvent(x, y, referenceWidth, referenceHeight);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMouseMoveAsMousePosition(JNIEnv *env, jclass clazz,
        jshort deltaX, jshort deltaY, jshort referenceWidth, jshort referenceHeight) {
    LiSendMouseMoveAsMousePositionEvent(deltaX, deltaY, referenceWidth, referenceHeight);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMouseButton(JNIEnv *env, jclass clazz, jbyte buttonEvent, jbyte mouseButton) {
    LiSendMouseButtonEvent(buttonEvent, mouseButton);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMultiControllerInput(JNIEnv *env, jclass clazz, jshort controllerNumber,
                                                           jshort activeGamepadMask, jint buttonFlags,
                                                           jbyte leftTrigger, jbyte rightTrigger,
                                                           jshort leftStickX, jshort leftStickY,
                                                           jshort rightStickX, jshort rightStickY) {
    LiSendMultiControllerEvent(controllerNumber, activeGamepadMask, buttonFlags,
        leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY);
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendControllerArrivalEvent(JNIEnv *env, jclass clazz,
                                                                      jbyte controllerNumber,
                                                                      jshort activeGamepadMask,
                                                                      jbyte type,
                                                                      jint supportedButtonFlags,
                                                                      jshort capabilities) {
    return LiSendControllerArrivalEvent(controllerNumber, activeGamepadMask, type, supportedButtonFlags, capabilities);
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendControllerTouchEvent(JNIEnv *env, jclass clazz,
                                                                    jbyte controllerNumber,
                                                                    jbyte eventType,
                                                                    jint pointerId, jfloat x,
                                                                    jfloat y, jfloat pressure) {
    return LiSendControllerTouchEvent(controllerNumber, eventType, pointerId, x, y, pressure);
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendControllerMotionEvent(JNIEnv *env, jclass clazz,
                                                                     jbyte controllerNumber,
                                                                     jbyte motionType, jfloat x,
                                                                     jfloat y, jfloat z) {
    return LiSendControllerMotionEvent(controllerNumber, motionType, x, y, z);
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendControllerBatteryEvent(JNIEnv *env, jclass clazz,
                                                                      jbyte controllerNumber,
                                                                      jbyte batteryState,
                                                                      jbyte batteryPercentage) {
    return LiSendControllerBatteryEvent(controllerNumber, batteryState, batteryPercentage);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendKeyboardInput(JNIEnv *env, jclass clazz, jshort keyCode, jbyte keyAction, jbyte modifiers, jbyte flags) {
    LiSendKeyboardEvent2(keyCode, keyAction, modifiers, flags);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMouseHighResScroll(JNIEnv *env, jclass clazz, jshort scrollAmount) {
    LiSendHighResScrollEvent(scrollAmount);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendMouseHighResHScroll(JNIEnv *env, jclass clazz, jshort scrollAmount) {
    LiSendHighResHScrollEvent(scrollAmount);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_sendUtf8Text(JNIEnv *env, jclass clazz, jbyteArray text) {
    // Bytes rather than a jstring: GetStringUTFChars() gives Java's own variant of UTF-8, which
    // writes emoji as two halves of three bytes each, and the host cannot decode those.
    jbyte* utf8Text = (*env)->GetByteArrayElements(env, text, NULL);
    if (utf8Text == NULL) {
        return;
    }

    LiSendUtf8TextEvent((const char*)utf8Text, (*env)->GetArrayLength(env, text));
    (*env)->ReleaseByteArrayElements(env, text, utf8Text, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_stopConnection(JNIEnv *env, jclass clazz) {
    LiStopConnection();
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_interruptConnection(JNIEnv *env, jclass clazz) {
    LiInterruptConnection();
}

JNIEXPORT jstring JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getStageName(JNIEnv *env, jclass clazz, jint stage) {
    return (*env)->NewStringUTF(env, LiGetStageName(stage));
}


JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getPendingAudioDuration(JNIEnv *env, jclass clazz) {
    return LiGetPendingAudioDuration();
}


// The counters are uint32_t, so they are widened into a jlong array to avoid
// presenting values above 2^31 as negative during long sessions.
//
// Since upstream 541e396 the library keeps the live counters as atomics in an internal struct and
// copies them into a caller-owned one, rather than handing out a pointer to a struct the receive
// threads are writing. The copy is a stack struct of a dozen relaxed loads, taken once a second
// while the perf overlay is visible and once for the end-of-stream summary - off every per-packet
// and per-frame path - so the race fix costs nothing worth measuring.
// byteCountReceived (upstream 31e90a8) is deliberately not exported yet: nothing reads it.
JNIEXPORT jlongArray JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getRTPAudioStats(JNIEnv *env, jclass clazz) {
    RTP_AUDIO_STATS stats;
    LiGetRTPAudioStats(&stats);
    jlong values[] = {
            (jlong)stats.packetCountAudio,
            (jlong)stats.packetCountFec,
            (jlong)stats.packetCountFecRecovered,
            (jlong)stats.packetCountFecFailed,
            (jlong)stats.packetCountOOS,
            (jlong)stats.packetCountInvalid,
            (jlong)stats.packetCountFecInvalid,
            (jlong)stats.packetCountDecryptFailed,
    };

    jlongArray array = (*env)->NewLongArray(env, sizeof(values) / sizeof(values[0]));
    if (array != NULL) {
        (*env)->SetLongArrayRegion(env, array, 0, sizeof(values) / sizeof(values[0]), values);
    }
    return array;
}

JNIEXPORT jlongArray JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getRTPVideoStats(JNIEnv *env, jclass clazz) {
    RTP_VIDEO_STATS stats;
    LiGetRTPVideoStats(&stats);
    jlong values[] = {
            (jlong)stats.packetCountVideo,
            (jlong)stats.packetCountFec,
            (jlong)stats.packetCountFecRecovered,
            (jlong)stats.packetCountFecFailed,
            (jlong)stats.packetCountOOS,
            (jlong)stats.packetCountInvalid,
            (jlong)stats.packetCountFecInvalid,
            (jlong)stats.packetCountDecryptFailed,
    };

    jlongArray array = (*env)->NewLongArray(env, sizeof(values) / sizeof(values[0]));
    if (array != NULL) {
        (*env)->SetLongArrayRegion(env, array, 0, sizeof(values) / sizeof(values[0]), values);
    }
    return array;
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getPortFlagsFromStage(JNIEnv *env, jclass clazz, jint stage) {
    return LiGetPortFlagsFromStage(stage);
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getPortFlagsFromTerminationErrorCode(JNIEnv *env, jclass clazz, jint errorCode) {
    return LiGetPortFlagsFromTerminationErrorCode(errorCode);
}

JNIEXPORT jstring JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_stringifyPortFlags(JNIEnv *env, jclass clazz, jint portFlags, jstring separator) {
    const char* separatorStr = (*env)->GetStringUTFChars(env, separator, NULL);
    char outputBuffer[512];

    LiStringifyPortFlags(portFlags, separatorStr, outputBuffer, sizeof(outputBuffer));

    (*env)->ReleaseStringUTFChars(env, separator, separatorStr);
    return (*env)->NewStringUTF(env, outputBuffer);
}

JNIEXPORT jlong JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getMicroseconds(JNIEnv *env, jclass clazz) {
    return (jlong)LiGetMicroseconds();
}

JNIEXPORT jlong JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getEstimatedRttInfo(JNIEnv *env, jclass clazz) {
    uint32_t rtt, variance;

    if (!LiGetEstimatedRttInfo(&rtt, &variance)) {
        return -1;
    }

    return ((uint64_t)rtt << 32U) | variance;
}

JNIEXPORT jstring JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_getLaunchUrlQueryParameters(JNIEnv *env, jclass clazz) {
    return (*env)->NewStringUTF(env, LiGetLaunchUrlQueryParameters());
}

// Maps a USB VID/PID to a LI_CTYPE_* value via SDL's controller database, so the host knows which
// button glyphs to display. Returns LI_CTYPE_UNKNOWN for devices the database doesn't list.
JNIEXPORT jbyte JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_guessControllerType(JNIEnv *env, jclass clazz, jint vendorId, jint productId) {
    unsigned int unDeviceID = MAKE_CONTROLLER_ID(vendorId, productId);
    for (int i = 0; i < sizeof(arrControllers) / sizeof(arrControllers[0]); i++) {
        if (unDeviceID == arrControllers[i].m_unDeviceID) {
            switch (arrControllers[i].m_eControllerType) {
                case k_eControllerType_XBox360Controller:
                case k_eControllerType_XBoxOneController:
                // SDL split the Elite controllers out of XBoxOneController
                case k_eControllerType_XBoxEliteController:
                    return LI_CTYPE_XBOX;

                case k_eControllerType_PS3Controller:
                case k_eControllerType_PS4Controller:
                case k_eControllerType_PS5Controller:
                // SDL split the DualSense Edge out of PS5Controller
                case k_eControllerType_PS5EdgeController:
                    return LI_CTYPE_PS;

                case k_eControllerType_WiiController:
                case k_eControllerType_SwitchProController:
                case k_eControllerType_SwitchJoyConLeft:
                case k_eControllerType_SwitchJoyConRight:
                case k_eControllerType_SwitchJoyConPair:
                case k_eControllerType_SwitchInputOnlyController:
                case k_eControllerType_Switch2ProController:
                case k_eControllerType_Switch2InputOnlyController:
                    return LI_CTYPE_NINTENDO;

                // Valve's own gamepads, all of which match what LI_CTYPE_STEAM describes:
                // an Xbox-style face layout plus dual touchpads, gyro and grip buttons.
                case k_eControllerType_SteamController:
                case k_eControllerType_SteamControllerV2:
                // The Steam Deck's built-in controller, reachable here only if a host box
                // ever enumerates one over USB
                case k_eControllerType_SteamControllerNeptune:
                    return LI_CTYPE_STEAM;

                // Deliberately unmapped: 8BitDoController and XInputPS4Controller cover
                // devices with varying button layouts, so guessing a type would be worse
                // than reporting unknown. The same applies to two Steam-adjacent types:
                // HoriSteamController is a plain Xbox-layout pad with none of the touchpads,
                // gyro or grips LI_CTYPE_STEAM implies, and SteamControllerTriton is the
                // Steam Frame hardware behind the Proteus and Nereid dongles, which is not
                // a gamepad layout at all. Reporting either as LI_CTYPE_STEAM would have
                // the host prompting for controls that are not on the device.

                default:
                    return LI_CTYPE_UNKNOWN;
            }
        }
    }
    return LI_CTYPE_UNKNOWN;
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_guessControllerHasPaddles(JNIEnv *env, jclass clazz, jint vendorId, jint productId) {
    // Xbox Elite and DualSense Edge controllers have paddles
    return SDL_IsJoystickXboxOneElite(vendorId, productId) || SDL_IsJoystickDualSenseEdge(vendorId, productId);
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_guessControllerHasShareButton(JNIEnv *env, jclass clazz, jint vendorId, jint productId) {
    // Xbox Elite and DualSense Edge controllers have paddles
    return SDL_IsJoystickXboxSeriesX(vendorId, productId);
}

JNIEXPORT jbyteArray JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_patchH264Sps(JNIEnv *env, jclass clazz,
                                                      jbyteArray spsData, jint spsLength,
                                                      jint levelIdc, jint numRefFrames,
                                                      jint profileIdc, jint flags) {
    if (spsData == NULL || spsLength <= 0 ||
        levelIdc < 0 || levelIdc > 255 ||
        profileIdc < 0 || profileIdc > 255 ||
        numRefFrames < 0) {
        return NULL;
    }

    jsize arrayLen = (*env)->GetArrayLength(env, spsData);
    if (spsLength > arrayLen) {
        return NULL;
    }

    uint8_t* inBuf = (uint8_t*)malloc((size_t)spsLength);
    if (inBuf == NULL) {
        return NULL;
    }

    (*env)->GetByteArrayRegion(env, spsData, 0, spsLength, (jbyte*)inBuf);
    if ((*env)->ExceptionCheck(env)) {
        free(inBuf);
        return NULL;
    }

    h264_sps_patch_config_t config = {
        .level_idc = (uint8_t)levelIdc,
        .profile_idc = (uint8_t)profileIdc,
        .num_ref_frames = numRefFrames,
        .flags = (uint32_t)flags,
    };

    uint8_t* outBuf = NULL;
    size_t outLength = 0;
    int rc = h264_sps_patch(inBuf, (size_t)spsLength, &config, &outBuf, &outLength);
    free(inBuf);

    if (rc != H264_SPS_PATCH_OK || outBuf == NULL || outLength == 0 || outLength > (size_t)INT32_MAX) {
        h264_sps_patch_free(outBuf);
        return NULL;
    }

    jbyteArray result = (*env)->NewByteArray(env, (jsize)outLength);
    if (result == NULL || (*env)->ExceptionCheck(env)) {
        h264_sps_patch_free(outBuf);
        return NULL;
    }

    (*env)->SetByteArrayRegion(env, result, 0, (jsize)outLength, (const jbyte*)outBuf);
    h264_sps_patch_free(outBuf);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, result);
        return NULL;
    }

    return result;
}
