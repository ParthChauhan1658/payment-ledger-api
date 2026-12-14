package com.paymentledger.api;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.paymentledger.webhook.WebhookEvent;
import com.paymentledger.webhook.WebhookEventQueries;

@RestController
@RequestMapping("/v1/webhook-events")
public class WebhookEventController {

    private static final Set<String> STATUSES = Set.of("PENDING", "DELIVERED", "DEAD_LETTER");

    private final WebhookEventQueries events;

    public WebhookEventController(WebhookEventQueries events) {
        this.events = events;
    }

    public record EventList(List<Item> data) {
    }

    public record Item(
            String id,
            String type,
            String status,
            int attempts,
            @JsonProperty("next_retry_at") Instant nextRetryAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonRawValue String payload) {
    }

    @GetMapping
    public EventList list(@RequestParam(required = false) String status) {
        String filter = status == null ? null : status.toUpperCase(Locale.ROOT);
        if (filter != null && !STATUSES.contains(filter)) {
            throw new InvalidRequestException("status must be pending, delivered or dead_letter");
        }
        return new EventList(events.list(filter).stream().map(WebhookEventController::toItem).toList());
    }

    private static Item toItem(WebhookEvent event) {
        return new Item(PublicId.EVENT.format(event.id()), event.type(), event.status().toLowerCase(Locale.ROOT),
                event.attempts(), event.nextRetryAt(), event.createdAt(), event.payload());
    }
}
