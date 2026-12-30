package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for the limit on decoder recoveries. */
class RecoveryBudgetTest {

    private final RecoveryBudget budget = new RecoveryBudget();

    @Test
    @DisplayName("allows ten recoveries in a row and no more")
    void spendsItsTries() {
        long now = 5_000;
        for (int i = 1; i <= RecoveryBudget.MAX_TRIES; i++) {
            assertFalse(budget.isSpent(now), "before try " + i);
            assertEquals(i, budget.spend(now));
            now += 200;
        }
        assertTrue(budget.isSpent(now));
    }

    @Test
    @DisplayName("never runs out while the recoveries are far enough apart")
    void forgetsRecoveriesThatWorked() {
        long now = 0;
        for (int i = 0; i < 100; i++) {
            assertFalse(budget.isSpent(now));
            assertEquals(1, budget.spend(now));
            now += RecoveryBudget.QUIET_MS;
        }
    }

    @Test
    @DisplayName("measures the quiet time from the last recovery, not the first")
    void quietTimeStartsAtTheLastTry() {
        long now = 0;
        for (int i = 1; i <= RecoveryBudget.MAX_TRIES; i++) {
            assertEquals(i, budget.spend(now));
            now += RecoveryBudget.QUIET_MS - 1;
        }
        assertTrue(budget.isSpent(now));
        assertFalse(budget.isSpent(now + 1));
    }

    @Test
    @DisplayName("starts over after a reset")
    void reset() {
        for (int i = 0; i < RecoveryBudget.MAX_TRIES; i++) {
            budget.spend(1_000);
        }
        budget.reset();
        assertFalse(budget.isSpent(1_000));
        assertEquals(1, budget.spend(1_000));
    }
}
