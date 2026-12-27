package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.LoginRequest;
import com.github.peacockxt.dto.request.OAuth2LoginRequest;
import com.github.peacockxt.dto.request.createrequest.RefreshTokenRequest;
import com.github.peacockxt.dto.request.createrequest.RegisterRequest;
import com.github.peacockxt.dto.response.TokenResponse;
import com.github.peacockxt.service.storage.AvatarService;
import com.github.peacockxt.service.user.Oauth2UserLoginService;
import com.github.peacockxt.service.user.UserLoginService;
import com.github.peacockxt.service.user.UserSignUpService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/auth")
public class AuthController {
    private final UserLoginService userLoginService;
    private final UserSignUpService userSignUpService;
    private final Oauth2UserLoginService oauth2UserLoginService;
    private final AvatarService avatarService;

    @PostMapping("/register")
    public ResponseEntity<TokenResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(userSignUpService.register(request));
    }

    @PostMapping("/login")
    public ResponseEntity<TokenResponse> login(@RequestBody LoginRequest request) {
        return ResponseEntity.ok(userLoginService.login(request));
    }

    @PostMapping("/oauth2/login")
    public ResponseEntity<TokenResponse> oauth2Login(@Valid @RequestBody OAuth2LoginRequest request) {
        return ResponseEntity.ok(oauth2UserLoginService.login(request));
    }

    @PostMapping("/refresh")
    public ResponseEntity<TokenResponse> refreshToken(@RequestBody RefreshTokenRequest request) {
        return ResponseEntity.ok(userLoginService.refresh(request.refreshToken()));
    }

    @Idempotent
    @DeleteMapping("/delete-avatar")
    public ResponseEntity<String> deleteAvatar(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @RequestHeader("X-User-Id") Long userId) {
        avatarService.deleteAvatarLink(userId);
        return ResponseEntity.ok().build();
    }
}
