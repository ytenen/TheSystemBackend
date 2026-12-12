package org.smorodin.core.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RepeatableProgressTest {

    @Test
    void sevenRepetitionsDoNotReachTheFirstMilestone() {
        RepeatableProgress result = RepeatableProgress.afterAddition(0, 7, 10);

        assertEquals(7, result.totalProgress());
        assertEquals(7, result.progressInCurrentCycle());
        assertEquals(3, result.remainingToNextReward());
        assertEquals(0, result.newMilestones());
    }

    @Test
    void threeMoreRepetitionsReachTheFirstMilestone() {
        RepeatableProgress result = RepeatableProgress.afterAddition(7, 3, 10);

        assertEquals(10, result.totalProgress());
        assertEquals(0, result.progressInCurrentCycle());
        assertEquals(10, result.remainingToNextReward());
        assertEquals(1, result.newMilestones());
    }

    @Test
    void thirtySevenPlusEightCrossesOnlyMilestoneFour() {
        RepeatableProgress result = RepeatableProgress.afterAddition(37, 8, 10);

        assertEquals(45, result.totalProgress());
        assertEquals(5, result.progressInCurrentCycle());
        assertEquals(5, result.remainingToNextReward());
        assertEquals(3, result.previousMilestone());
        assertEquals(4, result.lastMilestone());
        assertEquals(1, result.newMilestones());
    }

    @Test
    void fortyFivePlusFiveReachesMilestoneFiveAndStartsANewCycle() {
        RepeatableProgress result = RepeatableProgress.afterAddition(45, 5, 10);

        assertEquals(50, result.totalProgress());
        assertEquals(0, result.progressInCurrentCycle());
        assertEquals(10, result.remainingToNextReward());
        assertEquals(1, result.newMilestones());
    }

    @Test
    void progressOverflowIsRejected() {
        assertThrows(ArithmeticException.class,
                () -> RepeatableProgress.afterAddition(Long.MAX_VALUE, 1, 10));
    }

    @Test
    void invalidProgressAndThresholdAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> RepeatableProgress.afterAddition(-1, 1, 10));
        assertThrows(IllegalArgumentException.class,
                () -> RepeatableProgress.afterAddition(0, 0, 10));
        assertThrows(IllegalArgumentException.class,
                () -> RepeatableProgress.afterAddition(0, 1, 0));
    }
}
