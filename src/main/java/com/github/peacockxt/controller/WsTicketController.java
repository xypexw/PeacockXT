package com.github.peacockxt.controller;

import com.github.peacockxt.infrastructure.cache.TicketRedisStore;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ws-ticket")
@RequiredArgsConstructor
@Slf4j
public class WsTicketController {

    private final TicketRedisStore ticketRedisStore;
    private final AccessGuard accessGuard;

    public record WsTicketResponse(String ticket, long expiresInSeconds) {}

    @PostMapping
    public ResponseEntity<WsTicketResponse> issueTicket(
            @RequestHeader("X-User-Id") Long userId
    ) {
        accessGuard.requireActiveCaller(userId);

        String ticket = UUID.randomUUID().toString();
        ticketRedisStore.saveWsTicket(ticket, userId);

        log.debug("Issued WS ticket for userId={}", userId);

        return ResponseEntity.ok(
                new WsTicketResponse(ticket, RedisKey.WS_TICKET.getTtl().toSeconds())
        );
    }
}
