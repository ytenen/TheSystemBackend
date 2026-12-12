package org.smorodin.infrastructure.web.dto.quest;

import java.util.List;

public record RepeatableProgressResponseDto(
        Long questId,
        long totalProgress,
        long progressInCurrentCycle,
        long remainingToNextReward,
        List<RepeatableMilestoneRewardDto> rewardsGranted
) {}
