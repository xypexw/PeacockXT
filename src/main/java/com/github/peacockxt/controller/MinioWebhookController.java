package com.github.peacockxt.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.service.storage.MinioWebhookService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/api/minio")
@RequiredArgsConstructor
@Slf4j
public class MinioWebhookController {

    private final MinioWebhookService minioWebhookService;

    @Value("${minio.webhook-secret}")
    private String webhookSecret;

    @PostMapping("/webhook")
    public ResponseEntity<String> handleMinioEvent(
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            @RequestBody JsonNode payload
    ) {
        if (!isAuthorizedWebhook(authorizationHeader)) {
            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.UNAUTHORIZED.value())
                    .addKeyValue(Field.LABEL_REASON, "invalid_bearer_secret")
                    .log("Rejected unauthorized MinIO webhook request");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        minioWebhookService.processEventPayload(payload);
        return ResponseEntity.ok("Received");
    }

    private boolean isAuthorizedWebhook(String authorizationHeader) {
        if (webhookSecret == null || webhookSecret.isBlank() || authorizationHeader == null) {
            return false;
        }
        byte[] expected = ("Bearer " + webhookSecret).getBytes(StandardCharsets.UTF_8);
        byte[] actual = authorizationHeader.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }
}
