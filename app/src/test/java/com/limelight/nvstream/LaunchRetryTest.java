package com.limelight.nvstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class LaunchRetryTest {

    /** Records everything the loop reports, in order. */
    private static final class Recorder implements LaunchRetry.Reporter, LaunchRetry.Sleeper {
        final List<String> events = new ArrayList<>();
        LaunchRetry.Failure finalFailure;

        @Override
        public void retrying(LaunchRetry.Failure failure, int attempt) {
            events.add("retry " + attempt);
        }

        @Override
        public void failed(LaunchRetry.Failure failure, int attempt) {
            events.add("failed " + attempt);
            finalFailure = failure;
        }

        @Override
        public void sleep(long millis) {
            events.add("sleep " + millis);
        }
    }

    @Test
    @DisplayName("a first-time success reports nothing")
    void successReportsNothing() {
        Recorder recorder = new Recorder();
        assertTrue(LaunchRetry.run(() -> null, recorder, recorder, () -> false));
        assertEquals(List.of(), recorder.events);
    }

    @Test
    @DisplayName("a definitive failure is reported at once, without a retry")
    void definitiveFailsAtOnce() {
        Recorder recorder = new Recorder();
        LaunchRetry.Failure notPaired = LaunchRetry.Failure.definitive("Device not paired with computer");

        assertFalse(LaunchRetry.run(() -> notPaired, recorder, recorder, () -> false));
        assertEquals(List.of("failed 1"), recorder.events);
        assertSame(notPaired, recorder.finalFailure);
    }

    @Test
    @DisplayName("a retryable failure that clears succeeds with no failure report")
    void retryableThenSuccess() {
        Recorder recorder = new Recorder();
        int[] calls = {0};
        LaunchRetry.Attempt attempt = () ->
                ++calls[0] < 3 ? LaunchRetry.Failure.retryable("Failed to launch application") : null;

        assertTrue(LaunchRetry.run(attempt, recorder, recorder, () -> false));
        assertEquals(List.of("retry 1", "sleep " + LaunchRetry.RETRY_DELAY_MS,
                "retry 2", "sleep " + LaunchRetry.RETRY_DELAY_MS), recorder.events);
    }

    /**
     * The bug this class was split out to fix: with the budget spent, the old loop returned
     * without telling anyone, and the screen stayed on the retry message for good.
     */
    @Test
    @DisplayName("running out of attempts reports the last failure exactly once")
    void exhaustionReportsOnce() {
        Recorder recorder = new Recorder();
        LaunchRetry.Failure launchFailed = LaunchRetry.Failure.retryable("Failed to launch application");

        assertFalse(LaunchRetry.run(() -> launchFailed, recorder, recorder, () -> false));

        List<String> expected = new ArrayList<>();
        for (int attempt = 1; attempt < LaunchRetry.ATTEMPTS; attempt++) {
            expected.add("retry " + attempt);
            expected.add("sleep " + LaunchRetry.RETRY_DELAY_MS);
        }
        expected.add("failed " + LaunchRetry.ATTEMPTS);
        assertEquals(expected, recorder.events);
        assertSame(launchFailed, recorder.finalFailure);
    }

    @Test
    @DisplayName("a definitive failure after retries stops the loop there")
    void definitiveAfterRetryable() {
        Recorder recorder = new Recorder();
        int[] calls = {0};
        LaunchRetry.Attempt attempt = () -> ++calls[0] == 1
                ? LaunchRetry.Failure.retryable(null)
                : LaunchRetry.Failure.definitive("The application is minimized.");

        assertFalse(LaunchRetry.run(attempt, recorder, recorder, () -> false));
        assertEquals(List.of("retry 1", "sleep " + LaunchRetry.RETRY_DELAY_MS, "failed 2"), recorder.events);
        assertEquals(2, calls[0]);
    }

    @Test
    @DisplayName("an interrupted pause ends the loop with no report and the interrupt kept")
    void interruptedPause() {
        List<String> events = new ArrayList<>();
        LaunchRetry.Reporter reporter = new LaunchRetry.Reporter() {
            @Override
            public void retrying(LaunchRetry.Failure failure, int attempt) {
                events.add("retry " + attempt);
            }

            @Override
            public void failed(LaunchRetry.Failure failure, int attempt) {
                events.add("failed " + attempt);
            }
        };
        LaunchRetry.Sleeper interrupted = millis -> {
            throw new InterruptedException();
        };

        try {
            assertFalse(LaunchRetry.run(() -> LaunchRetry.Failure.retryable(null), reporter, interrupted, () -> false));
            assertEquals(List.of("retry 1"), events);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // Clear the flag so it does not leak into the next test on this thread.
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("a connection stopped before the launch makes no attempt")
    void stoppedBeforeLaunch() {
        Recorder recorder = new Recorder();
        int[] calls = {0};
        LaunchRetry.Attempt attempt = () -> {
            calls[0]++;
            return null;
        };
        assertFalse(LaunchRetry.run(attempt, recorder, recorder, () -> true));
        assertEquals(0, calls[0]);
        assertEquals(List.of(), recorder.events);
    }

    @Test
    @DisplayName("a connection stopped during an attempt reports neither a retry nor a failure")
    void stoppedDuringAttempt() {
        Recorder recorder = new Recorder();
        boolean[] stopped = {false};
        for (LaunchRetry.Failure failure : List.of(LaunchRetry.Failure.retryable("r"), LaunchRetry.Failure.definitive("d"))) {
            stopped[0] = false;
            LaunchRetry.Attempt attempt = () -> {
                stopped[0] = true;
                return failure;
            };
            assertFalse(LaunchRetry.run(attempt, recorder, recorder, () -> stopped[0]));
        }
        assertEquals(List.of(), recorder.events);
    }

    @Test
    @DisplayName("a connection stopped during the pause makes no further attempt")
    void stoppedDuringPause() {
        Recorder recorder = new Recorder();
        boolean[] stopped = {false};
        int[] calls = {0};
        LaunchRetry.Attempt attempt = () -> {
            calls[0]++;
            return LaunchRetry.Failure.retryable("r");
        };
        assertFalse(LaunchRetry.run(attempt, recorder, millis -> stopped[0] = true, () -> stopped[0]));
        assertEquals(1, calls[0]);
        assertEquals(List.of("retry 1"), recorder.events);
    }

    @Test
    @DisplayName("the factories set only the message and the retry class")
    void factories() {
        assertEquals(new LaunchRetry.Failure("m", 0, 0, false), LaunchRetry.Failure.definitive("m"));
        assertEquals(new LaunchRetry.Failure("m", 0, 0, true), LaunchRetry.Failure.retryable("m"));
    }
}
