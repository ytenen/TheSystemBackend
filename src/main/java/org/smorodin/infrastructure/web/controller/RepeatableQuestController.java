package org.smorodin.infrastructure.web.controller;

import org.smorodin.core.model.Quest;
import org.smorodin.core.service.RepeatableQuestService;
import org.smorodin.infrastructure.auth.CustomUserDetails;
import org.smorodin.infrastructure.i18n.SystemQuestText;
import org.smorodin.infrastructure.web.dto.quest.RepeatableProgressRequestDto;
import org.smorodin.infrastructure.web.dto.quest.RepeatableQuestResponseDto;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/quests/repeatable")
public class RepeatableQuestController {
    private final RepeatableQuestService repeatableQuests;
    private final SystemQuestText systemQuestText;

    public RepeatableQuestController(
            RepeatableQuestService repeatableQuests,
            SystemQuestText systemQuestText
    ) {
        this.repeatableQuests = repeatableQuests;
        this.systemQuestText = systemQuestText;
    }

    @GetMapping
    public ResponseEntity<List<RepeatableQuestResponseDto>> getAll(
            @AuthenticationPrincipal CustomUserDetails user,
            Locale locale
    ) {
        List<RepeatableQuestResponseDto> response = repeatableQuests.getAll(user.getUserId())
                .stream()
                .map(view -> {
                    Quest quest = view.quest().toDomain();
                    long cycle = view.totalProgress() % quest.getTargets().get(view.action());
                    int threshold = quest.getTargets().get(view.action());
                    Map<String, Integer> statXp = quest.getStatXpRewards() == null
                            ? Map.of() : Map.copyOf(quest.getStatXpRewards());
                    return new RepeatableQuestResponseDto(
                            quest.getId(),
                            quest.getType(),
                            systemQuestText.title(quest, locale),
                            systemQuestText.description(quest, locale),
                            view.action(),
                            view.totalProgress(),
                            threshold,
                            cycle,
                            threshold - cycle,
                            view.milestonesGranted(),
                            quest.getExpReward(),
                            statXp
                    );
                })
                .toList();
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                .body(response);
    }

    @PostMapping("/{questId}/progress")
    public ResponseEntity<String> addProgress(
            @AuthenticationPrincipal CustomUserDetails user,
            @PathVariable Long questId,
            @RequestBody RepeatableProgressRequestDto request,
            Locale locale
    ) {
        if (request == null) {
            throw new IllegalArgumentException("Request is required");
        }
        String response = repeatableQuests.addProgress(
                user.getUserId(), questId, request.amount(), request.requestId(), locale
        );
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                .body(response);
    }
}
