package org.smorodin.infrastructure.web.dto.quest;

import java.util.Map;

public record RepeatableMilestoneRewardDto(
        long milestone,
        int expGranted,
        Map<String, Integer> statXpGranted
) {}
