package org.smorodin.core.model;

/**
 * Pure arithmetic for permanent Repeatable progress and milestone boundaries.
 * No game-day or period state participates in this calculation.
 */
public record RepeatableProgress(
        long totalProgress,
        long progressInCurrentCycle,
        long remainingToNextReward,
        long previousMilestone,
        long lastMilestone
) {
    public static RepeatableProgress afterAddition(
            long previousProgress, int amount, int rewardThreshold
    ) {
        if (previousProgress < 0) {
            throw new IllegalArgumentException("Previous progress cannot be negative");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("Progress amount must be positive");
        }
        if (rewardThreshold <= 0) {
            throw new IllegalArgumentException("Reward threshold must be positive");
        }

        long total = Math.addExact(previousProgress, (long) amount);
        long previousMilestone = previousProgress / rewardThreshold;
        long lastMilestone = total / rewardThreshold;
        long cycle = total % rewardThreshold;
        return new RepeatableProgress(
                total,
                cycle,
                rewardThreshold - cycle,
                previousMilestone,
                lastMilestone
        );
    }

    public long newMilestones() {
        return lastMilestone - previousMilestone;
    }
}
