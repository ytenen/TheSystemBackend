package org.smorodin.infrastructure.web.dto.quest;

import lombok.Getter;
import lombok.Setter;
import java.util.UUID;

@Getter
@Setter
public class ProgressRequestDto {

    private String action;
    private int amount;
    private UUID requestId;
}