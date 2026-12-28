# Module: User & Authentication (`user`)

> **Scope:** Local account registration (`Argon2id`), password login, stateless OAuth2/OIDC sign-in (Google ID Token verification with email auto-linking and JIT provisioning), HS256 JWT access/refresh token lifecycle, user profile reads/updates with self-only email PII protection, exact-username search, presence keys, and avatar deletion (`DELETE /api/auth/delete-avatar`).
> **Avatar Uploads:** Zero-Trust WebP avatar uploads are initiated via [Storage Module](../Storage/README.md) (`POST /api/v1/public-storage/upload-policy` with `type="USER_AVATAR"`) and committed asynchronously by `MinioWebhookService` invoking `AvatarService.updateAvatarLink`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/AuthController.java` | Public `/api/auth` routes (`register`, `login`, `oauth2/login`, `refresh`) and authenticated `@Idempotent` `delete-avatar` |
| Controller | `controller/UserController.java` | Authenticated `/api/v1/users` routes (`/me` GET & PUT, `/search`, `/{userId}`, bulk `?userIds=...`) |
| Auth Services | `service/user/UserSignUpService.java`, `UserLoginService.java`, `Oauth2UserLoginService.java` | Local signup, password authentication, refresh-token renewal, and 3-branch stateless OAuth2 login/provisioning |
| Profile Services | `service/user/UserProfileService.java`, `ReadUserService.java`, `service/storage/AvatarService.java` | Self-profile updates, batch/cached profile reads with PII masking, and transactional avatar link updates/deletion with MinIO cleanup |
| OAuth2 Security | `security/oauth2/OAuth2VerifierRegistry.java`, `GoogleOAuth2Verifier.java`, `OAuth2TokenVerifier.java`, `OAuth2UserInfo.java`, `configuration/OAuth2Config.java` | Provider registry and cryptographic Google ID Token verification (`GoogleIdTokenVerifier`) outside DB transactions |
| Core Security | `security/JwtService.java`, `security/guard/AccessGuard.java`, `configuration/PasswordConfig.java`, `filter/rest/IdempotencyInterceptor.java` | HS256 JWT minting, centralized `requireActiveCaller`/`requireActiveTargetUser`, Argon2id password encoder, and `@Idempotent` request guard |
| Pure Provider | `service/provider/UserProvider.java` | Read-only cached `findById(userId)` and static `toCacheUser(User)` mapper (strips `password` hash) |
| Cache Stores | `infrastructure/cache/UserSessionRedisStore.java`, `TicketRedisStore.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `service/RedisRetryManager.java` | Circuit-broken user profile/username/session/refresh/presence caching, fail-closed `IK_LOG`, and post-commit retry queue |
| Cache Model | `infrastructure/cache/models/CacheUser.java` | Java 21 `record` mirroring non-secret `user` columns for Redis serialization |
| Repositories | `repository/implementation/UserRepository.java`, `UserOAuthIdentityRepository.java` | MySQL persistence for `user` and `user_oauth_identity` tables |
| Entities & Enums | `models/User.java`, `models/UserOAuthIdentity.java`, `models/constant/UserStatus.java`, `models/constant/OAuth2Provider.java` | JPA schema definitions, unique indexes, canonical account statuses, and supported OAuth2 providers |
| DTOs | `RegisterRequest`, `LoginRequest`, `OAuth2LoginRequest`, `RefreshTokenRequest`, `UpdateUserProfileRequest`, `TokenResponse`, `UserResponse` | Validated API inputs and PII-filtered responses |

---

## 1. Overview & Actors

The `user` module owns digital identity, credential verification, session token issuance, and social profile discovery across PeacockXTR. It bridges anonymous authentication entry points with authenticated profile management while shielding sensitive credentials (`password` hashes are never placed in Redis or API payloads) and private PII (`email` is returned strictly to the account owner).

**Authorized Actors:**
- **Anonymous Clients:** Allowed to call local registration, password login, OAuth2/OIDC login, and refresh-token exchange (`/api/auth/register`, `/login`, `/oauth2/login`, `/refresh`).
- **Active Authenticated Users:** Identified by gateway-injected `X-User-Id` (`> 0`) and verified via `AccessGuard.requireActiveCaller` (status must not be in `INACTIVE`, `SUSPENDED`, `BANNED`, `DELETED`). Allowed to read profiles, search by exact username, update their own profile (`/api/v1/users/me`), and delete their own avatar (`/api/auth/delete-avatar`).
- **Automated System Actors:** `MinioWebhookService` invokes `AvatarService.updateAvatarLink` after verified public avatar uploads; `RedisRetryManager` (`@Scheduled(fixedDelay = 5_000)`) asynchronously drains failed cache invalidations and post-commit avatar cleanup tasks.

### REST API Inventory

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `POST` | `/api/auth/register` | No | None | Anonymous | `@Valid RegisterRequest`: `username` (`@NotBlank`, `3..50`, `^[a-zA-Z0-9._-]+$`), `email` (`@NotBlank`, `@Email`, `<=255`), `password` (`@NotBlank`, `8..128`), `firstName` (`@NotBlank`, `<=100`), `lastName` (`@NotBlank`, `<=100`) | `201 Created` -> `TokenResponse(accessToken, refreshToken)` |
| `POST` | `/api/auth/login` | No | None | Anonymous (non-blocked local account) | `LoginRequest(username, password)` (no `@Valid`; service checks non-null/non-blank) | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `POST` | `/api/auth/oauth2/login` | No | None | Anonymous (verified IdP email, non-blocked account) | `@Valid OAuth2LoginRequest`: `provider` (`@NotBlank`), `token` (`@NotBlank`), `redirectUri` (optional) | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `POST` | `/api/auth/refresh` | No | None | Refresh token holder (non-blocked account) | `RefreshTokenRequest(refreshToken)` (no `@Valid`; service checks non-null/non-blank) | `200 OK` -> `TokenResponse(newAccessToken, sameRefreshToken)` |
| `DELETE` | `/api/auth/delete-avatar` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Authenticated user (existing DB row) | None | `200 OK` (empty body) |
| `GET` | `/api/v1/users/me` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | None | `200 OK` -> `UserResponse` (`email` populated) |
| `PUT` | `/api/v1/users/me` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active authenticated user | `@Valid UpdateUserProfileRequest`: `firstName` (`<=100`), `lastName` (`<=100`), `bio` (`<=500`); at least 1 field non-null; non-null fields must not be blank | `200 OK` -> `UserResponse` (`email` populated) |
| `GET` | `/api/v1/users/search` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Query `@RequestParam String username` (non-blank; exact normalized match) | `200 OK` -> `UserResponse` (`email` only if self) |
| `GET` | `/api/v1/users/{userId}` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Path `userId` (`Long`) | `200 OK` -> `UserResponse` (`email` only if self) |
| `GET` | `/api/v1/users` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Query `@RequestParam List<Long> userIds` (max `100` IDs) | `200 OK` -> `List<UserResponse>` (deduplicated, request-ordered, omits unknown/`DELETED`, `email` only on self) |

---

## 2. States, Roles & Glossary

### Account Statuses, Roles & Identity Providers

| Dimension | Canonical Values | Code Enum / Constant | Runtime Semantics |
| :--- | :--- | :--- | :--- |
| **Account Status (Allowed)** | `ACTIVE`, `DEFAULT` | `UserStatus` | Permitted to authenticate, refresh tokens, call protected APIs, and be resolved as active targets. Newly registered and OAuth2-provisioned accounts start in `ACTIVE`. |
| **Account Status (Blocked)** | `INACTIVE`, `SUSPENDED`, `BANNED` | `UserStatus.BLOCKED_VALUES` | `UserStatus.isBlocked(status)` returns `true`. Rejected with `403 FORBIDDEN` on login, OAuth2 login/auto-link, token refresh, `AccessGuard.requireActiveCaller`, `requireActiveTargetUser`, and profile update. Still readable via `ReadUserService` (only `DELETED` is hidden on reads). |
| **Account Status (Deleted)** | `DELETED` | `UserStatus.DELETED` | Included in `BLOCKED_VALUES` (`403` for caller/login/refresh/target guard) AND filtered out as `404 NOT_FOUND` (single/search/profile update) or omitted (bulk read) in `ReadUserService` and `UserProfileService`. |
| **System Role** | `MEMBER` (default) | `UserSignUpService.DEFAULT_SYSTEM_ROLE`, `Oauth2UserLoginService.DEFAULT_SYSTEM_ROLE` | Stored on `user.system_role` and embedded as JWT `role` claim. Never exposed in `UserResponse`. |
| **OAuth2 Providers** | `GOOGLE` | `OAuth2Provider` | Case-insensitive parsing (`OAuth2Provider.parse`). Extensible via Spring `OAuth2TokenVerifier` beans registered in `OAuth2VerifierRegistry`. |
| **Local Password Sentinel** | `!OAUTH2_NO_LOCAL_PASSWORD!` | `UserLoginService.OAUTH2_NO_LOCAL_PASSWORD` | Assigned to `user.password` on OAuth2 JIT creation to satisfy `NOT NULL` while guaranteeing password login rejects with `401` before Argon2 verification. |

### User Account & Session State Lifecycle

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : Local Register or OAuth2 JIT Provision
    ACTIVE --> ACTIVE : Profile Update / OAuth2 Auto-Link / Token Refresh
    ACTIVE --> INACTIVE : Admin Deactivation
    ACTIVE --> SUSPENDED : Moderation Hold
    ACTIVE --> BANNED : Moderation Ban
    ACTIVE --> DELETED : Account Soft-Delete
    INACTIVE --> ACTIVE : Reactivation
    SUSPENDED --> ACTIVE : Hold Lifted
    BANNED --> ACTIVE : Unban
    INACTIVE --> DELETED : Account Soft-Delete
    SUSPENDED --> DELETED : Account Soft-Delete
    BANNED --> DELETED : Account Soft-Delete
    DELETED --> [*] : Hidden from Reads and Blocked on Auth
```

### Redis Keyspace & Domain Glossary

| Term / `RedisKey` | Redis Pattern / MySQL Table | Type / Storage | Base TTL + Jitter | Store / Component | Details & Fields |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `RedisKey.USER_PROFILE` | `peacockxt:user:{userId}:profile` | `VALUE` (JSON) | `7 days` + `0..1799s` | `UserSessionRedisStore` (`userRedisTemplate`) | Stores `CacheUser` record: `(userId, userName, firstName, lastName, email, systemRole, config, status, updateAt, createAt, createBy, updateBy, avatarUrl, bio)`. **Never stores `password`**. Guarded by `RedisOperationGuard`. |
| `RedisKey.USER_MAPPING_USERNAME` | `peacockxt:user:mapping:username:{username}` | `VALUE` (`Long`) | `7 days` + `0..1799s` | `UserSessionRedisStore` (`userIdRedisTemplate`) | Normalized lowercase username -> `userId` index accelerating `GET /api/v1/users/search`. |
| `RedisKey.SESSION_TOKEN` | `peacockxt:session:token:{accessToken}` | `VALUE` (`String`) | `15 min` (no jitter) | `UserSessionRedisStore` (`stringRedisTemplate`) | Value is `String.valueOf(userId)`. Aligns with `ACCESS_TOKEN_EXP = 900_000 ms`. |
| `RedisKey.REFRESH_TOKEN` | `peacockxt:session:refresh_token:{refreshToken}` | `VALUE` (`String`) | `7 days` (no jitter) | `UserSessionRedisStore` (`stringRedisTemplate`) | Value is `String.valueOf(userId)`. Authoritative server-side lookup during `POST /api/auth/refresh`. Aligns with `REFRESH_TOKEN_EXP = 604_800_000 ms`. |
| `RedisKey.USER_ONLINE` | `peacockxt:user:{userId}:online` | `VALUE` (`String`) | `10 sec` (no jitter) | `UserSessionRedisStore` (`stringRedisTemplate`) | Stores epoch millis (`System.currentTimeMillis()`) for heartbeat presence via `markUserOnline`, `isUserOnline`, `findOnlineUserIds` (`MGET`). |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{ik}` | `VALUE` (`String`) | `24 hours` (no jitter) | `TicketRedisStore` (`stringRedisTemplate`) | Fail-closed idempotency lock (`"STARTED"` -> HTTP status code) enforced by `IdempotencyInterceptor` on `PUT /api/v1/users/me` and `DELETE /api/auth/delete-avatar`. |
| Table `user` | MySQL `user` | Relational | Persistent | `UserRepository` / `User.java` | PK `user_id` (Snowflake ID); `UNIQUE INDEX idx_username_unique (user_name)`; `UNIQUE` column `email`; `NOT NULL` on `user_name`, `email`, `password`; `TEXT` on `config`, `bio`. |
| Table `user_oauth_identity` | MySQL `user_oauth_identity` | Relational | Persistent | `UserOAuthIdentityRepository` / `UserOAuthIdentity.java` | PK `identity_id` (Snowflake ID); `UNIQUE CONSTRAINT uk_oauth_provider_subject (provider, provider_user_id)`; `INDEX idx_oauth_user_id (user_id)`. |
| `JwtService` Tokens | HS256 JWT | Stateless + Redis | `15m` / `7d` | `security/JwtService.java` | Access token claims: `sub=userId`, `role=systemRole`, `userName`, `iat`, `exp`. Refresh token claims: `sub=userId`, `iat`, `exp`. |

---

## 3. Main Flows (Happy Paths)

### 3.1 Local Registration & Session Bootstrap (`POST /api/auth/register`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as AuthController
    participant Svc as UserSignUpService
    participant DB as UserRepository (MySQL)
    participant Enc as PasswordEncoder (Argon2id)
    participant JWT as JwtService
    participant Redis as UserSessionRedisStore

    Client->>Ctrl: POST /api/auth/register (RegisterRequest)
    Ctrl->>Ctrl: Bean Validation (@Valid RegisterRequest)
    Ctrl->>Svc: register(request)
    Svc->>Svc: Normalize username/email (trim + lowercase) and trim names
    Svc->>DB: existsByUserName(normalizedUsername)
    Svc->>DB: existsByEmail(normalizedEmail)
    Svc->>Enc: encode(rawPassword)
    Svc->>DB: saveAndFlush(User with Snowflake ID, status=ACTIVE, role=MEMBER, avatar=default_avatar)
    Svc->>JWT: generateAccessToken(15m) & generateRefreshToken(7d)
    Svc->>Svc: Register TransactionSynchronization.afterCommit()
    DB-->>Svc: Transaction COMMIT
    Svc->>Redis: cacheUserProfile(CacheUser) [7d + jitter]
    Svc->>Redis: cacheUsernameMapping(username, userId) [7d + jitter]
    Svc->>Redis: saveSessionToken(userId, accessToken) [15m]
    Svc->>Redis: saveRefreshToken(userId, refreshToken) [7d]
    Svc-->>Ctrl: TokenResponse(accessToken, refreshToken)
    Ctrl-->>Client: 201 Created
```

1. `AuthController.register` validates `RegisterRequest` with Jakarta Bean Validation (`@Valid`) before invoking `@Transactional UserSignUpService.register`.
2. `UserSignUpService` normalizes `username` and `email` using `trim().toLowerCase(Locale.ROOT)`, trims `firstName` and `lastName`, and performs pre-insert uniqueness checks against `userRepository.existsByUserName` and `existsByEmail`.
3. A Snowflake ID (`SnowflakeIdGenerator.nextId()`) is assigned, the password is hashed with `Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()`, and the entity is flushed immediately (`saveAndFlush`) so any concurrent unique constraint violation surfaces inside the transaction.
4. `JwtService` mints an HS256 Access Token (`900_000 ms`) and Refresh Token (`604_800_000 ms`).
5. Inside `TransactionSynchronization.afterCommit()`, `UserSessionRedisStore` warms `USER_PROFILE` (without `password`), `USER_MAPPING_USERNAME`, `SESSION_TOKEN`, and `REFRESH_TOKEN`, then `201 Created` with `TokenResponse` is returned.

### 3.2 Password Login & Refresh Token Renewal (`POST /api/auth/login` & `/refresh`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as AuthController
    participant Svc as UserLoginService
    participant DB as UserRepository (MySQL)
    participant Enc as PasswordEncoder (Argon2id)
    participant JWT as JwtService
    participant Redis as UserSessionRedisStore

    rect rgb(235, 245, 255)
        Note over Client,Redis: Flow A - Password Login
        Client->>Ctrl: POST /api/auth/login (LoginRequest)
        Ctrl->>Svc: login(request)
        Svc->>DB: findByUserName(request.username())
        Svc->>Enc: matches(rawPassword, user.password)
        Svc->>Svc: Verify !UserStatus.isBlocked(user.status)
        Svc->>JWT: generateAccessToken(15m) & generateRefreshToken(7d)
        Svc->>Redis: cacheUserProfile + cacheUsernameMapping + saveSessionToken + saveRefreshToken
        Svc-->>Client: 200 OK TokenResponse(accessToken, refreshToken)
    end

    rect rgb(240, 250, 240)
        Note over Client,Redis: Flow B - Refresh Token Exchange
        Client->>Ctrl: POST /api/auth/refresh (RefreshTokenRequest)
        Ctrl->>Svc: refresh(refreshToken)
        Svc->>Redis: findUserIdByRefreshToken(refreshToken)
        Svc->>DB: findById(userId)
        Svc->>Svc: Verify !UserStatus.isBlocked(user.status)
        Svc->>JWT: generateAccessToken(15m)
        Svc->>Redis: saveSessionToken(userId, newAccessToken)
        Svc-->>Client: 200 OK TokenResponse(newAccessToken, sameRefreshToken)
    end
```

1. **Login:** `UserLoginService.login` verifies non-blank credentials, fetches the `User` by username, rejects `null` users, OAuth2-only sentinel hashes (`!OAUTH2_NO_LOCAL_PASSWORD!`), and Argon2 mismatches uniformly with `401 UNAUTHORIZED` (`"Invalid username or password"`).
2. Active status is checked against `UserStatus.isBlocked`; valid users enter `issueTokensForUser(user)`, which generates fresh HS256 Access and Refresh tokens and populates all 4 Redis session/profile keys (`USER_PROFILE`, `USER_MAPPING_USERNAME`, `SESSION_TOKEN`, `REFRESH_TOKEN`).
3. **Refresh:** `UserLoginService.refresh` looks up `REFRESH_TOKEN` in Redis (`findUserIdByRefreshToken`), parses `userId`, reloads the authoritative `User` row from MySQL, and re-checks `UserStatus.isBlocked` (ensuring newly banned/deleted accounts cannot renew access).
4. A new 15-minute Access Token is generated and saved under `SESSION_TOKEN`; the original `refreshToken` is returned unchanged (non-rotating refresh token within its 7-day TTL).

### 3.3 Stateless OAuth2/OIDC Login (`POST /api/auth/oauth2/login`)

```mermaid
sequenceDiagram
    participant Client as Client / Mobile / Web
    participant Ctrl as AuthController
    participant Svc as Oauth2UserLoginService
    participant Reg as OAuth2VerifierRegistry
    participant GVer as GoogleOAuth2Verifier
    participant Tx as TransactionTemplate (MySQL)
    participant Login as UserLoginService
    participant Redis as UserSessionRedisStore

    Client->>Ctrl: POST /api/auth/oauth2/login (provider, token)
    Ctrl->>Svc: login(request)
    Note over Svc,GVer: Step 1 - Cryptographic Verification OUTSIDE DB Transaction
    Svc->>Reg: resolve(request.provider)
    Reg-->>Svc: GoogleOAuth2Verifier
    Svc->>GVer: verify(request) [Verify RS256 sig, aud, exp, sub, email]
    GVer-->>Svc: OAuth2UserInfo(provider, sub, email, emailVerified, firstName, lastName)
    Svc->>Svc: Require userInfo.emailVerified() == true
    Note over Svc,Tx: Step 2 - Short Programmatic DB Transaction
    Svc->>Tx: execute(findOrCreateInTransaction)
    alt Branch 1 - Existing (provider, sub)
        Tx-->>Svc: Existing linked User
    else Branch 2 - Verified email matches existing User
        Tx->>Tx: Verify !isBlocked -> saveAndFlush(UserOAuthIdentity)
        Tx-->>Svc: Auto-linked User
    else Branch 3 - First-time JIT User
        Tx->>Tx: Generate unique username -> saveAndFlush(User + UserOAuthIdentity)
        Tx-->>Svc: Newly provisioned User
    end
    Note over Svc,Tx: On DataIntegrityViolationException -> retry lookupExistingUser in clean TX
    Svc->>Svc: Final check !UserStatus.isBlocked(user.status)
    Note over Svc,Redis: Step 3 - Issue Tokens & Warm Caches
    Svc->>Login: issueTokensForUser(user)
    Login->>Redis: cacheUserProfile + cacheUsernameMapping + saveSessionToken + saveRefreshToken
    Login-->>Client: 200 OK TokenResponse(accessToken, refreshToken)
```

1. `Oauth2UserLoginService.login` resolves the verifier via `OAuth2VerifierRegistry` and executes `GoogleOAuth2Verifier.verify` **outside** any database transaction so HikariCP connections are never held during JWKS network I/O.
2. `GoogleOAuth2Verifier` validates `oauth2.google.client-ids` configuration, verifies the Google ID Token signature/audience/expiry, normalizes email to lowercase, extracts `given_name`/`family_name` (falling back to splitting `name` on the first space), and returns `OAuth2UserInfo`.
3. `emailVerified` must be `true`; otherwise the request fails immediately with `403 FORBIDDEN`.
4. Inside a short `TransactionTemplate` block, the service resolves the account across 3 branches (linked identity lookup -> verified-email auto-link -> JIT account creation) with automatic `DataIntegrityViolationException` race recovery.
5. After verifying the resolved account is not blocked, `userLoginService.issueTokensForUser(user)` mints the JWT pair and warms Redis caches.

### 3.4 Cache-Aside Profile Reads, PII Masking & Profile/Avatar Mutations

```mermaid
flowchart TD
    Start["User Read Request (/me, /search, /{userId}, ?userIds=...)"] --> Guard["AccessGuard.requireActiveCaller(requesterId)"]
    Guard --> Route{"Endpoint Type?"}

    Route -->|"/search?username="| Norm["Trim + lowercase username"]
    Norm --> UMap["Redis GET USER_MAPPING_USERNAME"]
    UMap -->|"Hit (userId)"| Single["Delegate to getUserById(requesterId, userId)"]
    UMap -->|"Miss"| DbUser["MySQL findByUserName(normalized)"]
    DbUser -->|"Missing or DELETED"| E404["404 NOT_FOUND: User does not exist"]
    DbUser -->|"Active/Non-Deleted"| WarmBoth["Cache USER_MAPPING_USERNAME & USER_PROFILE"] --> Mask

    Route -->|"/me, /{userId}, ?userIds=..."| Dedup["Check size <= 100, LinkedHashSet dedup, drop nulls"]
    Single --> Dedup
    Dedup --> MGet["UserSessionRedisStore.findUserProfiles (MGET USER_PROFILE)"]
    MGet --> FilterHit["Keep non-null & status != DELETED in userMap"]
    FilterHit --> MissCheck{"Any missingIds?"}
    MissCheck -->|"Yes"| DbBatch["MySQL findAllById(missingIds)"]
    DbBatch --> FilterDb["Skip DELETED rows -> build CacheUser list (no password)"]
    FilterDb --> BatchSet["RedisBatch.multiSetWithTtl(USER_PROFILE, 7d + jitter)"]
    BatchSet --> Order["Reassemble in deduplicated request order"]
    MissCheck -->|"No"| Order
    Order --> Mask["Project UserResponse: email = isSelf ? user.email : null, compute fullName"]
    Mask --> Out["200 OK UserResponse / List of UserResponse"]
```

1. **Read & PII Protection (`ReadUserService`):** Every read endpoint first executes `AccessGuard.requireActiveCaller(requesterId)` (backed by `UserProvider.findById`). Bulk lookups cap input at `100` IDs, deduplicate preserving order, perform a single Redis `MGET` (`findUserProfiles`), batch-query MySQL (`findAllById`) only for misses, and pipeline-backfill non-`DELETED` rows via `RedisBatch.multiSetWithTtl` (`CHUNK_SIZE = 250`).
2. **Exact-Username Search:** Normalizes input to lowercase, checks `USER_MAPPING_USERNAME` first, and on miss queries `userRepository.findByUserName(normalized)` while warming both `USER_MAPPING_USERNAME` and `USER_PROFILE`.
3. **Self-Only Email Masking:** `toResponse` populates `email` **only** when `requesterId.equals(user.userId())`; for all other users `email` is `null` (omitted via `@JsonInclude(NON_NULL)`).
4. **Profile Update (`PUT /api/v1/users/me`):** Protected by `@Idempotent` (`IK_LOG`). Validates non-blank fields, trims and saves `firstName`/`lastName`/`bio` in MySQL, and registers `afterCommit()` to call `userSessionRedisStore.evictUserProfile(userId)` (preventing stale cache reads).
5. **Avatar Mutation (`AvatarService`):** Both `updateAvatarLink` (from `MinioWebhookService`) and `deleteAvatarLink` (`DELETE /api/auth/delete-avatar`, sets `avatarUrl = ""`) run inside `@Transactional`, then inside `executeAfterCommit()` evict `USER_PROFILE` and delete the superseded MinIO object **only** if `oldAvatarUrl.startsWith("avatars/")` and `!oldAvatarUrl.equals(newAvatarUrl)`, falling back to `RedisRetryManager.execute(task)` on failure.

---

## 4. Business Rules

### OAuth2 3-Branch Provisioning & Username Generation Decision Tree

```mermaid
flowchart TD
    In["Verified OAuth2UserInfo (provider, sub, email, emailVerified)"] --> Ev{"emailVerified == true?"}
    Ev -->|"No"| R403a["403 FORBIDDEN: OAuth2 account email is not verified"]
    Ev -->|"Yes"| B1{"Branch 1: findByProviderAndProviderUserId(provider, sub)?"}

    B1 -->|"Present"| U1{"userRepository.findById(identity.userId)?"}
    U1 -->|"Missing"| R401["401 UNAUTHORIZED: User does not exist"]
    U1 -->|"Found"| FinalBlk{"UserStatus.isBlocked(user.status)?"}

    B1 -->|"Absent"| B2{"Branch 2: userRepository.findByEmail(email)?"}
    B2 -->|"Present"| B2Blk{"UserStatus.isBlocked(existing.status)?"}
    B2Blk -->|"Yes"| R403b["403 FORBIDDEN: Account is locked or disabled"]
    B2Blk -->|"No"| Link["Insert UserOAuthIdentity (saveAndFlush)"] --> FinalBlk

    B2 -->|"Absent"| B3["Branch 3: JIT Provisioning"]
    B3 --> Gen["Sanitize email prefix (lowercase, keep only a-z, 0-9, dot, underscore, hyphen)"]
    Gen --> LenMin{"length < 3?"}
    LenMin -->|"Yes"| SetUser["base = 'user'"]
    LenMin -->|"No"| LenMax{"length > 35?"}
    LenMax -->|"Yes"| Trunc["base = base.substring(0, 35)"]
    LenMax -->|"No"| TryBase{"existsByUserName(base)?"}
    SetUser --> TryBase
    Trunc --> TryBase
    TryBase -->|"No"| Picked["Use base"]
    TryBase -->|"Yes"| Retry["Up to 3 retries: base + '_' + 6-char base36 SecureRandom"]
    Retry -->|"Unique found"| Picked
    Retry -->|"All 3 collide"| Fallback["Fallback username = 'u_' + userId"]
    Picked --> InsertBoth["saveAndFlush(User with !OAUTH2_NO_LOCAL_PASSWORD!, avatar='default_avatar') + saveAndFlush(UserOAuthIdentity)"]
    Fallback --> InsertBoth
    InsertBoth --> FinalBlk

    FinalBlk -->|"Yes"| R403c["403 FORBIDDEN: Account is locked or disabled"]
    FinalBlk -->|"No"| Issue["UserLoginService.issueTokensForUser(user) -> 200 OK TokenResponse"]
```

### Numbered Business Rules (`BR-USR-*`)

- **BR-USR-01 (Signup Input Validation & Normalization):** `RegisterRequest` enforces `username` (`3..50` chars matching `^[a-zA-Z0-9._-]+$`), valid `email` (`<= 255`), `password` (`8..128`), and non-blank `firstName`/`lastName` (`<= 100`). Before persistence, `username` and `email` are trimmed and lowercased (`Locale.ROOT`), while `firstName` and `lastName` are trimmed.
- **BR-USR-02 (Username & Email Uniqueness):** `UserSignUpService.register` checks `existsByUserName` (`409 CONFLICT`: `"Username already exists"`) and `existsByEmail` (`409 CONFLICT`: `"Email already exists"`), backed by MySQL `idx_username_unique` and unique `email` constraints enforced immediately via `saveAndFlush`.
- **BR-USR-03 (Signup Defaults & Argon2id Hashing):** New local accounts receive a Snowflake `userId`, `Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` password hash, `status = ACTIVE`, `systemRole = MEMBER`, `avatarUrl = "default_avatar"`, and self-audit stamps (`createBy = updateBy = userId`).
- **BR-USR-04 (Anti-Enumeration & Sentinel Password Guard):** `UserLoginService.login` returns the exact same `401 UNAUTHORIZED` (`"Invalid username or password"`) when `request`/fields are null or blank, the username does not exist, `user.password` is null, `user.password` equals `!OAUTH2_NO_LOCAL_PASSWORD!`, or Argon2 verification fails.
- **BR-USR-05 (Blocked Account Enforcement):** `UserStatus.isBlocked(status)` treats `INACTIVE`, `SUSPENDED`, `BANNED`, and `DELETED` (case-insensitive, trimmed) as blocked. Blocked accounts are rejected with `403 FORBIDDEN` on password login, OAuth2 login/auto-link, token refresh (`"Account is locked or disabled"`), and all guarded endpoints via `AccessGuard.requireActiveCaller` (`"User account is blocked or deleted"`).
- **BR-USR-06 (JWT Issuance & Fixed Lifetimes):** Access Tokens are signed with HS256 (`900_000 ms` = 15 min) containing `sub`, `role`, and `userName` claims, and stored in Redis `SESSION_TOKEN` (15 min TTL, no jitter). Refresh Tokens (`604_800_000 ms` = 7 days) contain only `sub` and are stored in Redis `REFRESH_TOKEN` (7 days TTL, no jitter).
- **BR-USR-07 (Refresh Token Verification & Non-Rotation):** `POST /api/auth/refresh` validates the refresh token strictly by Redis lookup (`REFRESH_TOKEN`). Missing/blank/expired tokens throw `403 FORBIDDEN` (`"Refresh token is invalid or expired"`). The service reloads the user from MySQL (`403`: `"User does not exist"` if deleted from DB), re-checks `UserStatus.isBlocked`, issues a new 15-minute Access Token, and returns the existing Refresh Token.
- **BR-USR-08 (Outside-Transaction OAuth2 Verification):** `Oauth2UserLoginService` executes provider resolution (`OAuth2VerifierRegistry.resolve`) and cryptographic token verification (`GoogleOAuth2Verifier.verify`) before opening a database transaction, preventing JWKS network calls from pinning HikariCP connections.
- **BR-USR-09 (Google OIDC Claims & Verified Email Mandate):** `GoogleOAuth2Verifier` requires non-empty `oauth2.google.client-ids` (`500 INTERNAL_ERROR` if unconfigured), requires non-blank `sub` and `email` claims (`401 UNAUTHORIZED` if missing), lowercases `email`, falls back from `given_name`/`family_name` to splitting `name` on the first space, and `Oauth2UserLoginService` strictly rejects `emailVerified == false` (`403 FORBIDDEN`).
- **BR-USR-10 (OAuth2 3-Branch Provisioning & Auto-Linking):** Inside `TransactionTemplate`, OAuth2 login checks: (1) existing `(provider, provider_user_id)` row in `user_oauth_identity`; (2) existing `user` with matching verified `email` (must not be blocked; inserts new `UserOAuthIdentity` linking the provider); (3) JIT creation of a new `ACTIVE` `MEMBER` user with `password = !OAUTH2_NO_LOCAL_PASSWORD!`, `avatarUrl = "default_avatar"`, `firstName` defaulting to email prefix if blank, and a linked `UserOAuthIdentity`.
- **BR-USR-11 (JIT Unique Username Generation):** Derived from lowercased email prefix stripped of `[^a-z0-9._-]`; defaults to `"user"` if `< 3` chars and truncates to `35` chars if longer. On collision, tries up to `3` random suffixes (`_<6-char base36 SecureRandom>`) and deterministically falls back to `"u_" + userId`.
- **BR-USR-12 (Concurrent OAuth2 Provisioning Recovery):** If a double-click triggers `DataIntegrityViolationException` on `uk_oauth_provider_subject`, `idx_username_unique`, or unique `email`, `Oauth2UserLoginService` catches the race and retries a clean read transaction (`lookupExistingUser` by `(provider, sub)` then `email`) before rethrowing if still unresolved.
- **BR-USR-13 (Profile Update Validation & Cache Eviction):** `PUT /api/v1/users/me` requires `AccessGuard.requireActiveCaller`, at least one non-null field among `firstName`, `lastName`, `bio` (`400`: `"At least one profile field must be provided"`), and rejects blank values on any provided field (`400`). Trimmed updates are persisted to MySQL and `USER_PROFILE` is evicted inside `afterCommit()` (never written directly before commit).
- **BR-USR-14 (Bulk User Lookup Limits & Ordering):** `GET /api/v1/users?userIds=...` caps requests at `100` IDs (`MAX_BULK_USERS = 100`, `400 VALIDATION_ERROR` if exceeded), returns `[]` on empty or all-null lists, deduplicates via `LinkedHashSet` preserving caller order, silently omits non-existent and `DELETED` users, and never caches `DELETED` users into Redis.
- **BR-USR-15 (Single Read & Exact-Username Search Filtering):** `GET /api/v1/users/{userId}` and `GET /api/v1/users/search?username=...` reject `DELETED` or non-existent users with `404 NOT_FOUND` (`"User does not exist"`). Search trims and lowercases `username` and rejects null/blank input (`400`: `"Username is required"`).
- **BR-USR-16 (Self-Only Email PII Masking & FullName Composition):** `ReadUserService.toResponse` sets `email = isSelf ? user.email() : null`. `fullName` joins trimmed `firstName` and `lastName` with a single space, returns whichever single part is non-empty, or `null` if both are empty. `CacheUser` and `UserResponse` never include `password`.
- **BR-USR-17 (Avatar Cleanup Guard & Retry Fallback):** `AvatarService.updateAvatarLink` and `deleteAvatarLink` (sets `avatarUrl = ""`) evict `USER_PROFILE` and delete the previous MinIO object after commit **only** when `oldAvatarUrl` is non-blank, differs from `newAvatarUrl`, and starts with `"avatars/"` (protecting `"default_avatar"` and external/seeded assets). If the post-commit task throws or no transaction is active, `RedisRetryManager.execute(task)` queues up to 3 scheduled retries (`5s` delay, max queue `5,000`).
- **BR-USR-18 (Idempotency Enforcement via `IK_LOG`):** `PUT /api/v1/users/me` and `DELETE /api/auth/delete-avatar` are annotated `@Idempotent`. `IdempotencyInterceptor` acquires `SETNX peacockxt:ik:{userId}:{method}:{url}:{ik} = "STARTED"` (TTL 24h) via fail-closed `TicketRedisStore`. Concurrent duplicates receive `409 Conflict`; completed replays return the cached HTTP status code; failures (`ex != null` or status `>= 400`) delete the key so clients can retry.
- **BR-USR-19 (Redis Circuit Breaker Semantics):** All `UserSessionRedisStore` calls run through `RedisOperationGuard` (opens for `15_000 ms` after `5` consecutive failures). Reads fall back to `null`/empty (triggering MySQL fallback); writes skip retry to avoid stale overwrite; invalidations (`evictUserProfile`) enqueue onto `RedisRetryManager` on open circuit or failure.

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Invalid signup DTO field | Blank field, bad regex/length on `username`, invalid `email`, `password` `< 8` or `> 128` | `BR-USR-01` | `400 Bad Request` | `VALIDATION_ERROR` | First Bean Validation message (e.g., `"Username must be between 3 and 50 characters"`, `"Invalid email format"`, `"Password must be between 8 and 128 characters"`). |
| Duplicate username on register | Normalized `username` already exists in MySQL | `BR-USR-02` | `409 Conflict` | `CONFLICT` | `"Username already exists"` (pre-check) or `"Resource conflict or constraint violation"` (`GlobalExceptionHandler` on concurrent `DataIntegrityViolationException`). |
| Duplicate email on register | Normalized `email` already exists in MySQL | `BR-USR-02` | `409 Conflict` | `CONFLICT` | `"Email already exists"` (pre-check) or `"Resource conflict or constraint violation"` on concurrent race. |
| Null/blank or wrong login credentials | Missing username/password, unknown user, wrong Argon2 hash, or OAuth2-only `!OAUTH2_NO_LOCAL_PASSWORD!` user | `BR-USR-04` | `401 Unauthorized` | `UNAUTHORIZED` | `"Invalid username or password"` (uniform response prevents account enumeration and password-less crashes). |
| Blocked user logs in or refreshes | `user.status` in `{INACTIVE, SUSPENDED, BANNED, DELETED}` | `BR-USR-05` | `403 Forbidden` | `FORBIDDEN` | `"Account is locked or disabled"`. |
| Missing/expired/unknown refresh token | `refreshToken` null/blank or `REFRESH_TOKEN` missing/expired in Redis (or Redis circuit open returning `null`) | `BR-USR-07`, `BR-USR-19` | `403 Forbidden` | `FORBIDDEN` | `"Refresh token is invalid or expired"`. |
| Refresh token references missing DB user | `REFRESH_TOKEN` maps to a `userId` no longer present in MySQL | `BR-USR-07` | `403 Forbidden` | `FORBIDDEN` | `"User does not exist"`. |
| Unsupported or disabled OAuth2 provider | `provider` not in `OAuth2Provider` enum or no verifier bean registered | `BR-USR-08` | `400 Bad Request` | `VALIDATION_ERROR` | `"Unsupported OAuth2 provider: <raw>"` or `"OAuth2 provider is not enabled: <provider>"`. |
| Google client IDs not configured | `oauth2.google.client-ids` empty/blank | `BR-USR-09` | `500 Internal Server Error` | `INTERNAL_ERROR` | `"Google OAuth2 client ID is not configured"`. |
| Invalid/expired Google ID Token or missing claims | Signature/audience/expiry fails (`verify()` returns `null` or throws `GeneralSecurityException`/`IllegalArgumentException`), or `sub`/`email` blank | `BR-USR-09` | `401 Unauthorized` | `UNAUTHORIZED` | `"Invalid or expired Google ID token"` or `"Google ID token is missing required identity claims"`. |
| Google JWKS network outage | `GoogleIdTokenVerifier.verify` throws `IOException` | `BR-USR-08`, `BR-USR-09` | `500 Internal Server Error` | `INTERNAL_ERROR` | `"Unable to verify Google ID token right now"`. |
| Unverified OAuth2 email | `payload.getEmailVerified()` is `false` or `null` | `BR-USR-09` | `403 Forbidden` | `FORBIDDEN` | `"OAuth2 account email is not verified"`. Blocks account takeover via unverified IdP emails. |
| OAuth2 concurrent double-click race | Two simultaneous first-time logins hit unique constraint (`DataIntegrityViolationException`) | `BR-USR-12` | `200 OK` *(or `409` if still unresolved)* | — / `CONFLICT` | Catches `DataIntegrityViolationException`, executes clean `lookupExistingUser` transaction, and returns valid `TokenResponse` for the winning row. |
| Missing/invalid `X-User-Id` on `/api/v1/users/**` | Missing header, `<= 0`, or non-existent user | `BR-USR-05` | `401 Unauthorized` | `UNAUTHORIZED` | `"User authentication is required"` (`null` or `<= 0`) or `"User does not exist"`. On `@Idempotent` routes (`PUT /me`, `DELETE /delete-avatar`), missing `X-User-Id` is rejected earlier by `IdempotencyInterceptor` (`400`, plain text `"Missing X-UserId header"`). |
| Missing `X-Idempotency-Key` on `@Idempotent` route | Header absent or blank on `PUT /api/v1/users/me` or `DELETE /api/auth/delete-avatar` | `BR-USR-18` | `400 Bad Request` | *(raw text)* | `IdempotencyInterceptor` short-circuits with `"Missing X-Idempotency-Key header"`. |
| Double-click / Replay on `@Idempotent` route | Same `(userId, method, url, X-Idempotency-Key)` sent while in-flight or after completion | `BR-USR-18` | `409 Conflict` *(in-flight)* / Cached `2xx` *(replay)* | *(raw text / empty body)* | In-flight (`"STARTED"`) returns `409` `"Request is already in progress"`; completed key replays cached HTTP status (`200`) with empty body without re-executing the service. |
| Empty or blank fields in `PUT /api/v1/users/me` | All 3 fields `null`, or any provided field is whitespace-only | `BR-USR-13` | `400 Bad Request` | `VALIDATION_ERROR` | `"At least one profile field must be provided"`, `"First name must not be blank"`, `"Last name must not be blank"`, or `"Bio must not be blank"`. |
| Reading unknown or `DELETED` user | `GET /api/v1/users/{userId}` or `/search?username=...` hits missing or `DELETED` user | `BR-USR-15` | `404 Not Found` | `NOT_FOUND` | `"User does not exist"`. In bulk `GET /api/v1/users?userIds=...`, missing/`DELETED` IDs are silently omitted. |
| Bulk user query exceeds limit | `userIds.size() > 100` | `BR-USR-14` | `400 Bad Request` | `VALIDATION_ERROR` | `"Maximum 100 userIds per request"`. |
| Blank username query param | `GET /api/v1/users/search?username=   ` | `BR-USR-15` | `400 Bad Request` | `VALIDATION_ERROR` | `"Username is required"`. Missing param entirely triggers `MissingServletRequestParameterException` (`400 VALIDATION_ERROR`). |
| Deleting avatar for non-existent user | `DELETE /api/auth/delete-avatar` with unknown `userId` | `BR-USR-17` | `404 Not Found` | `NOT_FOUND` | `"User does not exist"`. `IdempotencyInterceptor.afterCompletion` deletes `IK_LOG` because status `>= 400`. |
| Redis unavailable / Circuit OPEN | `>= 5` consecutive Redis errors trip `RedisOperationGuard` for `15s` | `BR-USR-18`, `BR-USR-19` | `200 OK` *(reads)* / `403` *(refresh)* / `500` *(`@Idempotent`)* | — / `FORBIDDEN` / `INTERNAL_ERROR` | Profile reads degrade transparently to MySQL; `evictUserProfile` queues to `RedisRetryManager`; `REFRESH_TOKEN` fails closed (`403`); `TicketRedisStore` (`IK_LOG`) fails closed (`500`). |
