package com.limelight.binding.input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ArrivalRetryTest {

    @Test
    void anArrivalTheHostTakesIsNotRetriedOrLogged() {
        ArrivalRetry.Outcome outcome = ArrivalRetry.outcome(false, true);

        assertEquals(ArrivalRetry.Outcome.SENT, outcome);
        assertFalse(outcome.pending);
        assertFalse(outcome.shouldLog);
    }

    @Test
    void aFailedFirstAttemptIsRetriedAndLoggedOnce() {
        // The case the retry exists for: a pad reporting before the stream is up, where common-c
        // returns -2 for the arrival.
        ArrivalRetry.Outcome outcome = ArrivalRetry.outcome(false, false);

        assertEquals(ArrivalRetry.Outcome.DEFERRED, outcome);
        assertTrue(outcome.pending);
        assertTrue(outcome.shouldLog);
    }

    @Test
    void aFailedRetryStaysPendingWithoutLoggingAgain() {
        // Retried on every report, ~120 Hz for a Pro Controller, so this must stay silent.
        ArrivalRetry.Outcome outcome = ArrivalRetry.outcome(true, false);

        assertEquals(ArrivalRetry.Outcome.STILL_PENDING, outcome);
        assertTrue(outcome.pending);
        assertFalse(outcome.shouldLog);
    }

    @Test
    void aSuccessfulRetryClearsThePendingStateAndLogsOnce() {
        ArrivalRetry.Outcome outcome = ArrivalRetry.outcome(true, true);

        assertEquals(ArrivalRetry.Outcome.SENT_AFTER_RETRY, outcome);
        assertFalse(outcome.pending);
        assertTrue(outcome.shouldLog);
    }

    @Test
    void aControllerThatConnectsBeforeTheStreamLogsExactlyTwice() {
        // Deferred, then ~120 silent retries a second while the connection comes up, then sent.
        boolean pending = false;
        int lines = 0;
        for (int report = 0; report < 500; report++) {
            boolean streamUp = report >= 480;
            ArrivalRetry.Outcome outcome = ArrivalRetry.outcome(pending, streamUp);
            pending = outcome.pending;
            if (outcome.shouldLog) {
                lines++;
            }
            if (!pending) {
                break;
            }
        }

        assertFalse(pending);
        assertEquals(2, lines);
    }

    @Test
    void theHostKnowsAControllerOnlyOnceItsArrivalHasGoneOut() {
        // Not numbered yet: its first status can land before its first input report
        assertFalse(ArrivalRetry.hostKnows(false, false));
        // Numbered before the stream was up, arrival still being retried
        assertFalse(ArrivalRetry.hostKnows(true, true));
        // Arrival sent, first time or after a retry
        assertTrue(ArrivalRetry.hostKnows(true, false));
    }
}
