package org.smorodin.infrastructure.web.dto.quest;

import org.smorodin.core.model.enums.QuestType;

import java.util.Map;

public record RepeatableQuestResponseDto(
        Long id,
        QuestType type,
        String title,
        String description,
        String action,
        long totalProgress,
        int rewardThreshold,
        long progressInCurrentCycle,
        long remainingToNextReward,
        long milestonesGranted,
        int expPerReward,
        Map<String, Integer> statXpPerReward
) {}
