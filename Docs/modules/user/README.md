# Module: User & Authentication (`user`)

> **Scope:** Login, JWT access/refresh token issuance, user profile caching, presence tracking, and avatar deletion (`DELETE /api/auth/delete-avatar`).
> **Avatar Uploads:** Zero-Trust WebP avatar updates are initiated via [PublicStorageController](../storage/README.md) (`POST /api/v1/public-storage/upload-policy` with `type="USER_AVATAR"`) and committed exclusively by `MinioWebhookService` upon successful MinIO upload (`POST /api/auth/setting-avatar` has been removed).

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/AuthController.java` | `/api/auth` endpoints (`login`, `refresh`, `setting-avatar`, `delete-avatar`) |
| Service | `service/user/UserLoginService.java` | Credential verification (Argon2id), JWT generation, Redis session/profile warm |
| Service | `service/storage/AvatarService.java` | Persists `user.avatar_url` (invoked by webhook or delete endpoint), evicts `USER_PROFILE`, and deletes old `avatars/{userId}/*` objects from MinIO |
| Provider | `service/provider/UserProvider.java` | Read-through `getUser(userId)` and `hasUser(userId)` returning `CacheUser` |
| Security | `security/JwtService.java`, `configuration/PasswordConfig.java` | HS256 JWT minting, Argon2id `PasswordEncoder` |
| Cache DAO | `infrastructure/cache/UserSessionRedisDao.java` | Manages `USER_PROFILE`, `USER_MAPPING_USERNAME`, `SESSION_TOKEN`, `REFRESH_TOKEN`, `USER_ONLINE` |
| Cache Model | `infrastructure/cache/models/CacheUser.java` | 1:1 flat mirror of `user` table (includes Argon2id `password` hash) |
| Repository | `repository/implementation/UserRepository.java` | `getUserByUserId`, `getUserByUserName` |
| Entity | `models/User.java` | MySQL `user` table (`idx_username_unique` on `user_name`) |

---

## 2. REST API Contract

Base path: `/api/auth`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `POST` | `/api/auth/login` | No | — | `LoginRequest(username, password)` | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `POST` | `/api/auth/refresh` | No | — | `RefreshTokenRequest(refreshToken)` | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `DELETE` | `/api/auth/delete-avatar` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `200 OK` (empty body) |

---

## 3. Redis Keys & TTLs (`UserSessionRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Jitter | Notes |
| :--- | :--- | :--- | :--- | :---: | :--- |
| `USER_PROFILE` | `peacockxt:user:{userId}:profile` | `VALUE` (`CacheUser`) | `7 days` | `+0..1799s` | Populated on login & `UserProvider.getUser()` cache miss |
| `USER_MAPPING_USERNAME` | `peacockxt:user:mapping:username:{username}` | `VALUE` (`Long`) | `7 days` | `+0..1799s` | Username -> `userId` lookup cache |
| `SESSION_TOKEN` | `peacockxt:session:token:{accessToken}` | `VALUE` (`String` userId) | `15 min` | None | Matches `ACCESS_TOKEN_EXP = 900_000 ms` |
| `REFRESH_TOKEN` | `peacockxt:session:refresh_token:{refreshToken}` | `VALUE` (`String` userId) | `7 days` | None | Matches `REFRESH_TOKEN_EXP = 604_800_000 ms` |
| `USER_ONLINE` | `peacockxt:user:{userId}:online` | `VALUE` (`String` epoch ms) | `10 sec` | None | Heartbeat-based online presence indicator |

---

## 4. Internal Execution Flows

### 4.1 Login Flow (`UserLoginService.login`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as AuthController
    participant Svc as UserLoginService
    participant DB as UserRepository (MySQL)
    participant JWT as JwtService
    participant Redis as UserSessionRedisDao

    Client->>Ctrl: POST /api/auth/login {username, password}
    Ctrl->>Svc: login(request)
    Svc->>DB: getUserByUserName(username)
    Svc->>Svc: Argon2id passwordEncoder.matches(raw, hash)
    alt Invalid credentials
        Svc-->>Client: 401 Unauthorized (ResponseStatusException)
    end
    Svc->>JWT: generateAccessToken(userId, username, systemRole, 15m)
    Svc->>JWT: generateRefreshToken(userId, 7d)
    Svc->>Redis: saveUserProfile(userId, CacheUser)
    Svc->>Redis: saveSessionToken(userId, accessToken)
    Svc->>Redis: saveRefreshToken(userId, refreshToken)
    Svc-->>Client: 200 OK {accessToken, refreshToken}
```

### 4.2 Token Refresh Flow (`UserLoginService.refresh`)
1. Reads `userIdStr = userSessionRedisDao.getUserIdByRefreshToken(refreshToken)` from `REFRESH_TOKEN`.
2. If `null` -> throws `403 Forbidden` (`ResponseStatusException`).
3. Loads `User` from `userRepository.getUserByUserId(userId)`; if `null` -> throws `403 Forbidden`.
4. Mints a new 15-minute `accessToken` via `JwtService`, persists it to `SESSION_TOKEN`, and returns `{ newAccessToken, refreshToken }` (refresh token is reused, not rotated).

### 4.3 Avatar Lifecycle & Old Object Cleanup (`AvatarService` + MinIO Webhook)
- **Avatar Update (Webhook-only):** Client requests a locked `image/webp` (max 5 MB) `PostPolicy` from `POST /api/v1/public-storage/upload-policy` (`type="USER_AVATAR"`), uploads directly to `/peacock-bucket-public`, and MinIO triggers `POST /api/minio/webhook` -> `MinioWebhookService` -> `avatarService.updateAvatarLink(objectKey, userId)`.
- **Avatar Delete (`DELETE /api/auth/delete-avatar`):** Calls `avatarService.deleteAvatarLink(userId)`, resetting `avatar_url = ""`.
- **Automatic MinIO Cleanup (`afterCommit`):** Both `updateAvatarLink` and `deleteAvatarLink` capture `oldAvatarUrl` before saving MySQL, then inside `afterCommit()` evict `USER_PROFILE` (`safeInvalidate`) and call `publicStorageUploader.deleteObject(oldAvatarUrl)` **only if** `oldAvatarUrl` starts with `"avatars/"` (seeded assets like `default_avatar.webp` are protected).

### 4.4 Cross-Domain Read-Through Lookup (`UserProvider`)
- `getUser(userId)`: Checks `USER_PROFILE` -> on miss, queries MySQL -> maps to `CacheUser` -> writes back to Redis (`safeWrite`) -> returns `CacheUser`.
- `hasUser(userId)`: Delegates to `getUser(userId) != null`.

---

## 5. Realtime Event Contract (RabbitMQ / WebSocket)

- **Published Events:** None currently dispatched by `UserLoginService` or `AvatarService`.
- **Reserved Destination:** `WebsocketDestination.USER` (`/topic/user.{userId}`) is reserved for personal user-level notifications.

---

## 6. Known Invariants & Caveats

- `UserLoginService.login` and `refresh` rely on Redis for `REFRESH_TOKEN` validation: if Redis is down or flushed, `refresh` returns `403 Forbidden` and forces re-login.
- `JwtService` signs tokens with HS256 using `${secretKey}`. Refresh tokens carry only `sub = userId` (used by APISIX for rate limiting).
