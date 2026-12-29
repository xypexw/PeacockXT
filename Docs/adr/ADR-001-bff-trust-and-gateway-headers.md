# ADR-001: BFF Trust Model & Gateway-Injected Identity Headers

- **Status:** Accepted *(Updated 2026-12-28: Added OAuth2/Register auth perimeter and `AccessGuard` batch enforcement)*
- **Date:** 2026-11-28 (Updated 2026-12-28)
- **Components:** `configuration/SecurityConfig.java`, `configuration/PasswordConfig.java`, `security/JwtService.java`, `security/oauth2/*`, `security/guard/AccessGuard.java`, `filter/rest/MDCLogFilter.java`, `controller/AuthController.java`, `controller/*`

---

## Context

PeacockXTR runs behind an API Gateway / Backend-for-Frontend (APISIX + BFF) tier in production. Re-parsing JWT signatures and repeating session lookups inside an internal Spring Security filter chain on every downstream service hop adds latency and duplicates edge authentication concerns. At the same time, trusting client- or BFF-supplied role/membership headers (`X-User-Role`, `X-Membership-Id`) creates a severe authorization-bypass and IDOR surface if BFF caches drift or routes are misconfigured.

## Request Perimeter & Header Trust Flow

```mermaid
flowchart LR
    CLIENT["Client (Browser / Mobile)"] -->|"Bearer JWT or Login/OAuth2"| EDGE["APISIX Gateway & BFF"]
    EDGE -->|"Strip client X-User-Id / X-User-Role"| EDGE
    EDGE -->|"Inject verified X-User-Id & X-Trace-Id"| MDC["MDCLogFilter (@Order 1)"]
    MDC -->|"Bind trace.id, user.id, http.request.method, url.path"| SEC["SecurityConfig (CSRF disabled, permitAll inside private net)"]

    SEC -->|"/api/auth/register, /login, /oauth2/login, /refresh"| AUTH["AuthController (Argon2id / Google OIDC / JJWT HS256)"]
    SEC -->|"/api/minio/webhook (APISIX blocked externally)"| MINIO_WH["MinioWebhookController (Constant-Time Bearer Secret)"]
    SEC -->|"/api/v1/** (Protected Domain APIs)"| GUARD["AccessGuard (Authoritative DB/Redis RBAC & Lifecycle Check)"]

    GUARD -->|"Resolve (X-User-Id, teamId) via USER_TEAM_MBS"| OK["Authorized Use-Case Service"]
    GUARD -.->|"Ignore untrusted X-Membership-Id / X-User-Role"| OK
    GUARD -->|"Missing/Blocked/Non-Member/PENDING/READER"| ERR["AppException (401 / 403 / 404) + traceId"]
```

## Decision

1. **Perimeter Authentication at Gateway/BFF:** APISIX/BFF validates client JWTs (`HS256`, issued by `JwtService` via `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/oauth2/login`, or `POST /api/auth/refresh`) and translates the verified subject into internal HTTP headers forwarded over the private network.
2. **Permissive Internal `SecurityFilterChain`:** `SecurityConfig` disables CSRF and uses `anyRequest().permitAll()` because PeacockXTR is deployed strictly inside the trusted internal network behind APISIX/BFF.
3. **Header Trust Classification:**
   - `X-User-Id` (**Authoritative Identity**): Authenticated caller's 64-bit Snowflake `userId`. Required on all protected REST endpoints and validated by `AccessGuard.requireAuthenticatedUserId` / `requireActiveCaller`.
   - `X-Idempotency-Key` (**Required on `@Idempotent` writes**): Scoped per `(userId, HTTP method, URI, key)` by `IdempotencyInterceptor` (`RedisKey.IK_LOG`).
   - `X-Trace-Id` (**Observability Correlation**): `MDCLogFilter` (`@Order(1)`) reads `X-Trace-Id` (or generates a UUID v4 if missing/blank), stores ECS keys `trace.id`, `user.id`, `http.request.method`, and `url.path` in SLF4J MDC (defined in `LoggingStandard.MdcKey`), echoes `X-Trace-Id` in the HTTP response header, logs a lean completion event (skipping `/actuator/`, `/swagger-ui`, `/v3/api-docs`), and executes `MDC.clear()` in `finally`. `GlobalExceptionHandler` attaches `trace.id` under the HTTP JSON `"traceId"` field of `ErrorResponse`.
   - `X-Team-Id` (**Optional Cross-Check Hint**): When supplied on endpoints without `{teamId}` in the path (e.g., comments), `AccessGuard` cross-checks that the target resource actually belongs to `X-Team-Id` (returning `404` on mismatch to prevent cross-team IDOR).
   - `X-Membership-Id` & `X-User-Role` (**Legacy Compatibility Only — NEVER TRUSTED**): Retained as `required = false` on legacy endpoints solely to avoid breaking older callers. Authorization **always** queries server-authoritative membership state via `(X-User-Id, teamId)` in `AccessGuard`.
4. **Credential & OAuth2 Security:**
   - Local passwords use **Argon2id** (`Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` via BouncyCastle in `PasswordConfig`).
   - OAuth2 login (`POST /api/auth/oauth2/login`) verifies external ID tokens server-side via `OAuth2VerifierRegistry` -> `GoogleOAuth2Verifier` (`GoogleIdTokenVerifier`), supports verified-email auto-linking and JIT account provisioning in `user_oauth_identity`, and never caches password hashes in Redis (`CacheUser` has no `password` field).

## Invariants & Security Boundaries

- **MUST NOT** expose PeacockXTR directly to the public internet without APISIX/BFF stripping external `X-User-Id`, `X-User-Role`, and blocking `/api/minio/*`, `/actuator/*`, `/swagger-ui/*`, `/v3/api-docs/*`.
- **MUST NOT** base any RBAC or ownership decision on `X-Membership-Id` or `X-User-Role`.
- **MUST** clear SLF4J `MDC` inside `MDCLogFilter`'s `finally` block so pooled servlet threads never leak `trace.id` or `user.id` across requests.

## Consequences

- **Pros:** Zero redundant JWT verification across internal calls, self-contained server-authoritative RBAC in `AccessGuard`, seamless correlation of logs and client errors via `X-Trace-Id`, and clean support for both local Argon2id and Google OIDC sign-in.
- **Cons:** Internal network boundary misconfiguration would allow `X-User-Id` spoofing; deployment hardening in APISIX (`apisix.yaml`) is mandatory.
