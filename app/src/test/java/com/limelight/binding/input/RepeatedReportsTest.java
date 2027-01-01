package com.limelight.binding.input;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for which reports of a USB-driven pad are worth sending. */
class RepeatedReportsTest {

    private static boolean isRepeat(RepeatedReports reports, int... values) {
        return reports.isRepeat(values[0], (short) values[1], (short) values[2],
                (short) values[3], (short) values[4], (byte) values[5], (byte) values[6]);
    }

    @Test
    @DisplayName("the first report is sent even if the pad is at rest")
    void firstReport() {
        RepeatedReports reports = new RepeatedReports();
        assertFalse(isRepeat(reports, 0, 0, 0, 0, 0, 0, 0));
        assertTrue(isRepeat(reports, 0, 0, 0, 0, 0, 0, 0));
        assertTrue(isRepeat(reports, 0, 0, 0, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("a change of any one value is sent, once, and so is the change back")
    void everyValueCounts() {
        for (int i = 0; i < 7; i++) {
            RepeatedReports reports = new RepeatedReports();
            int[] before = {1, 2, 3, 4, 5, 6, 7};
            isRepeat(reports, before);

            int[] after = before.clone();
            after[i]++;
            assertFalse(isRepeat(reports, after), "value " + i);
            assertTrue(isRepeat(reports, after), "value " + i);
            assertFalse(isRepeat(reports, before), "value " + i + " going back");
        }
    }

    @Test
    @DisplayName("after sendNext() a held stick is sent again, once")
    void sendNext() {
        RepeatedReports reports = new RepeatedReports();
        isRepeat(reports, 0, 0x7FFE, 0, 0, 0, 0, 0);

        reports.sendNext();
        assertFalse(isRepeat(reports, 0, 0x7FFE, 0, 0, 0, 0, 0));
        assertTrue(isRepeat(reports, 0, 0x7FFE, 0, 0, 0, 0, 0));
    }
}
