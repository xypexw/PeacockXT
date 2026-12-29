package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.updaterequest.UpdateUserProfileRequest;
import com.github.peacockxt.dto.response.UserResponse;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.service.user.ReadUserService;
import com.github.peacockxt.service.user.UserProfileService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/users")
@RequiredArgsConstructor
@Slf4j
public class UserController {

    private final ReadUserService readUserService;
    private final UserProfileService userProfileService;

    // 1. READ OWN PROFILE (GET)
    @GetMapping("/me")
    public ResponseEntity<UserResponse> getMyProfile(
            @RequestHeader(value = "X-User-Id", required = false) Long userId
    ) {
        return ResponseEntity.ok(readUserService.getUserById(userId, userId));
    }

    // 2. UPDATE OWN PROFILE (PUT)
    @Idempotent
    @PutMapping("/me")
    public ResponseEntity<UserResponse> updateMyProfile(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @RequestHeader("X-User-Id") Long userId,
            @Valid @RequestBody UpdateUserProfileRequest request
    ) {
        return ResponseEntity.ok(userProfileService.updateProfile(userId, request));
    }

    // 3. SEARCH USER BY EXACT USERNAME (GET)
    @GetMapping("/search")
    public ResponseEntity<UserResponse> searchUserByUsername(
            @RequestHeader(value = "X-User-Id", required = false) Long requesterId,
            @RequestParam String username
    ) {
        return ResponseEntity.ok(readUserService.searchByUsername(requesterId, username));
    }

    // 4. READ SINGLE USER PROFILE (GET)
    @GetMapping("/{userId}")
    public ResponseEntity<UserResponse> getUserById(
            @RequestHeader(value = "X-User-Id", required = false) Long requesterId,
            @PathVariable Long userId
    ) {
        long startNanos = System.nanoTime();
        UserResponse response = readUserService.getUserById(requesterId, userId);
        if (log.isDebugEnabled()) {
            LoggingStandard.USER_READ
                    .apply(log.atDebug(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_TARGET_USER_ID, userId)
                    .addKeyValue(Field.EVENT_DURATION, System.nanoTime() - startNanos)
                    .log("Read single user profile");
        }
        return ResponseEntity.ok(response);
    }

    // 5. READ USERS LIST VIA BULK API (GET)
    @GetMapping
    public ResponseEntity<List<UserResponse>> getUsers(
            @RequestHeader(value = "X-User-Id", required = false) Long requesterId,
            @RequestParam List<Long> userIds
    ) {
        long startNanos = System.nanoTime();
        List<UserResponse> responses = readUserService.getUsersByIds(requesterId, userIds);
        if (log.isDebugEnabled()) {
            LoggingStandard.USER_BATCH_READ
                    .apply(log.atDebug(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_BATCH_SIZE, userIds != null ? userIds.size() : 0)
                    .addKeyValue(Field.LABEL_RESULT_COUNT, responses.size())
                    .addKeyValue(Field.EVENT_DURATION, System.nanoTime() - startNanos)
                    .log("Read bulk user profiles");
        }
        return ResponseEntity.ok(responses);
    }
}
