# ADR-001: BFF Trust Model & Gateway-Injected Identity Headers

- **Status:** Accepted
- **Date:** 2026-11-28
- **Components:** `configuration/SecurityConfig.java`, `security/JwtService.java`, `filter/rest/MDCLogFilter.java`, `controller/*`

---

## Context

PeacockXTR sits behind an API Gateway / Backend-for-Frontend (APISIX + BFF) tier in deployment. Re-validating JWT signatures and repeatedly resolving session metadata in every internal Spring Security filter adds redundant overhead and couples internal microservice/modular-monolith controllers to external edge authentication concerns.

## Decision

1. **Perimeter Authentication at Gateway/BFF:** The APISIX Gateway / BFF validates the client's JWT (`HS256`, issued by `JwtService`) and translates verified claims/context into trusted internal HTTP headers forwarded to PeacockXTR.
2. **Permissive Internal `SecurityFilterChain`:** `SecurityConfig` disables CSRF and permits requests (`anyRequest().permitAll()`), assuming PeacockXTR is reachable only inside the trusted internal network behind the Gateway/BFF.
3. **Standard Trusted Headers:**
   - `X-User-Id`: Authenticated caller's Snowflake `userId`.
   - `X-Membership-Id`: Caller's Snowflake `membershipId` for the target team (resolved/aggregated by BFF).
   - `X-Team-Id`: Target `teamId` when not present in the URL path (e.g., `GET /api/v1/posts/{postId}/comments`).
   - `X-User-Role`: Caller's team role passed by BFF for specific operations (e.g., `DELETE /api/v1/teams/{teamId}`).
   - `X-Idempotency-Key`: Client/BFF-provided idempotency token for `@Idempotent` write endpoints.
   - `X-Trace-Id`: Distributed correlation ID; `MDCLogFilter` reads it (or generates a UUID if absent), binds `traceId` and `userId` to SLF4J MDC, echoes `X-Trace-Id` in the response header, and calls `MDC.clear()` in `finally`.
4. **Domain-Level Ownership Verification:** Even though headers are trusted, policies (`MessagePolicy`, `PostPolicy`, `CommentPolicy`) and services still cross-check relational invariants (e.g., `membership.userId == X-User-Id`, `membership.teamId == teamId`, `post.teamId == teamId`, `userId` is participant of `PrivateSession`) to prevent cross-team or cross-session IDOR.

## Invariants & Security Boundaries

- **MUST NOT** expose PeacockXTR directly to the public internet without the APISIX/BFF perimeter enforcing header stripping and JWT validation.
- **MUST** clear `MDC` in `MDCLogFilter.doFilterInternal`'s `finally` block to avoid leaking `traceId`/`userId` across Tomcat/servlet thread reuse.
- Password verification uses **Argon2id** (`Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` in `PasswordConfig`).

## Consequences

- **Pros:** Thin controllers, zero redundant JWT parsing on every internal call, simplified integration with BFF aggregation.
- **Cons:** Header spoofing would bypass identity checks if internal network isolation is misconfigured; some write endpoints (noted per module) rely on BFF pre-checking admin roles.
