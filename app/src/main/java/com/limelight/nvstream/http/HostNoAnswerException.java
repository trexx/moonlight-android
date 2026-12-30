package com.limelight.nvstream.http;

import java.io.IOException;

/**
 * The host took a request to launch, resume or quit and did not answer it in time. It may still be working
 * on it, so sending another one is not safe, unlike after a connection that never came up.
 */
public class HostNoAnswerException extends IOException {
    private static final long serialVersionUID = 1L;

    HostNoAnswerException(IOException cause) {
        super("The host did not answer in time. Check the PC and try again.", cause);
    }
}
