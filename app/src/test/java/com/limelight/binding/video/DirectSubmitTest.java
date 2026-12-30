package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for which decoders are fed from the network receive thread. */
class DirectSubmitTest {

    @Test
    @DisplayName("the Shield's decoders are")
    void shield() {
        assertTrue(DirectSubmit.isSafeFor("OMX.Nvidia.h264.decode"));
        assertTrue(DirectSubmit.isSafeFor("OMX.Nvidia.h265.decode"));
    }

    @Test
    @DisplayName("the Homatics' decoders are not, whatever the codec")
    void homatics() {
        assertFalse(DirectSubmit.isSafeFor("c2.amlogic.avc.decoder"));
        assertFalse(DirectSubmit.isSafeFor("c2.amlogic.hevc.decoder"));
        assertFalse(DirectSubmit.isSafeFor("c2.amlogic.av1.decoder"));
        assertFalse(DirectSubmit.isSafeFor("C2.AMLOGIC.AVC.DECODER"));
    }

    @Test
    @DisplayName("other Codec2 decoders still are")
    void otherCodec2() {
        assertTrue(DirectSubmit.isSafeFor("c2.android.avc.decoder"));
    }

    @Test
    @DisplayName("an unknown decoder is not")
    void unknown() {
        assertFalse(DirectSubmit.isSafeFor("OMX.google.h264.decoder"));
        assertFalse(DirectSubmit.isSafeFor(""));
    }
}
