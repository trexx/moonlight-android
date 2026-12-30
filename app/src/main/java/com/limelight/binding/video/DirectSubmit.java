package com.limelight.binding.video;

import java.util.List;
import java.util.Locale;

/**
 * Decides whether frames go to a decoder straight from the thread that receives them.
 *
 * <p>With direct submit, moonlight-common-c hands each frame over on the thread that reads the video
 * socket. That saves a thread switch, and it is right for a decoder that always takes a frame at
 * once. While a decoder makes that thread wait, nothing reads the socket: its buffer fills up and the
 * kernel throws packets away, which looks exactly like a bad network. Without direct submit,
 * common-c queues the frames for a thread of their own and the socket is read all the while.
 *
 * <p>Pure, so that the choice can be tested. {@link MediaCodecHelper} cannot be loaded on a JVM.
 */
final class DirectSubmit {

    // Decoders that accept input quickly enough
    private static final List<String> PREFIXES = List.of(
            "omx.qcom", "omx.sec", "omx.exynos", "omx.brcm", "omx.ti", "omx.arc", "omx.nvidia",
            // Codec2, except for the ones below
            "c2.");

    // The Homatics' decoders. Another project measured this on a Box R 4K Plus, which has the same
    // chip: AV1 at 1440p and 60 Mbps over Wi-Fi, 75 seconds each. With direct submit 63 frames were
    // lost for good and the kernel dropped about 650 packets a minute. Without it, 0 or 1 frame and
    // no packets. Their build carried other patches too, so section 45 of HARDWARE_TESTING.md asks for
    // the same comparison here.
    private static final List<String> TOO_SLOW_PREFIXES = List.of("c2.amlogic");

    private DirectSubmit() {}

    static boolean isSafeFor(String decoderName) {
        return startsWithAny(decoderName, PREFIXES) && !startsWithAny(decoderName, TOO_SLOW_PREFIXES);
    }

    private static boolean startsWithAny(String name, List<String> prefixes) {
        String lowerCaseName = name.toLowerCase(Locale.ENGLISH);
        for (String prefix : prefixes) {
            if (lowerCaseName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
