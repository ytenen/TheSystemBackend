package org.smorodin.infrastructure.web.dto.quest;

import java.util.UUID;

public record RepeatableProgressRequestDto(int amount, UUID requestId) {}
