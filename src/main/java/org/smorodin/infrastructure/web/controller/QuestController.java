package org.smorodin.infrastructure.web.controller;

import org.smorodin.core.model.Quest;
import org.smorodin.core.service.UnifiedQuestService;
import org.smorodin.infrastructure.auth.CustomUserDetails;
import org.smorodin.infrastructure.i18n.SystemQuestText;
import org.smorodin.infrastructure.web.dto.quest.ProgressRequestDto;
import org.smorodin.infrastructure.web.dto.quest.QuestResponseDto;
import org.smorodin.infrastructure.web.dto.quest.UpdateDailyQuestRequestDto;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/quests")
public class QuestController {
    private final UnifiedQuestService lifecycle;
    private final SystemQuestText systemQuestText;

    public QuestController(UnifiedQuestService lifecycle, SystemQuestText systemQuestText) {
        this.lifecycle = lifecycle;
        this.systemQuestText = systemQuestText;
    }

    @GetMapping("/daily")
    public ResponseEntity<QuestResponseDto> getDailyQuest(
            @AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = "X-Game-Time-Zone", required = false) String timeZone,
            Locale locale
    ) {
        UnifiedQuestService.DailyView view = lifecycle.daily(user.getUserId(), timeZone);
        Quest quest = view.quest();
        return ResponseEntity.ok(QuestResponseDto.builder()
                .id(quest.getId())
                .title(systemQuestText.title(quest, locale))
                .description(systemQuestText.description(quest, locale))
                .targets(quest.getTargets())
                .progress(view.progress())
                .expReward(quest.getExpReward())
                .statXpRewards(quest.getStatXpRewards())
                .completed(view.completed())
                .rewardClaimed(view.rewardClaimed())
                .rewardAvailable(!view.rewardClaimed())
                .periodKey(view.periodKey())
                .build());
    }

    @PostMapping("/daily/progress")
    public ResponseEntity<String> updateDailyProgress(
            @AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = "X-Game-Time-Zone", required = false) String timeZone,
            @RequestBody ProgressRequestDto request,
            Locale locale
    ) {
        if (request == null) {
            throw new IllegalArgumentException("Request is required");
        }
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                .body(lifecycle.progress(user.getUserId(), request.getAction(),
                        request.getAmount(), request.getRequestId(), timeZone, locale));
    }

    @PutMapping("/daily/settings")
    public ResponseEntity<Void> updateDailySettings(
            @AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = "X-Game-Time-Zone", required = false) String timeZone,
            @RequestBody UpdateDailyQuestRequestDto request
    ) {
        lifecycle.settings(user.getUserId(), request, timeZone);
        return ResponseEntity.noContent().build();
    }
}
