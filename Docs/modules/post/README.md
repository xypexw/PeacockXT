# Module: Post (`post`)

> **Scope:** Team-scoped discussion posts with CRUD operations, single-post detail lookup with cross-team IDOR protection, cursor-paginated feed (`limit = 40`), and cascading comment-index cleanup on delete.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/PostController.java` | `/api/v1/teams/{teamId}/posts` endpoints |
| Services | `service/post/CreatePostService.java`, `ReadPostService.java`, `UpdatePostService.java`, `DeletePostService.java` | Use-case logic |
| Policy | `policy/PostPolicy.java` | User/team/membership checks, `READER` write block, creator/admin rules |
| Provider | `service/provider/PostProvider.java` | Read-through `getPost(postId)` and `hasPost(postId)` |
| Cache DAO | `infrastructure/cache/PostRedisDao.java`, `CommentRedisDao.java` | `TEAM_POST_INDEX`, `POST_DATA`, and child `POST_COMMENT_INDEX` deletion |
| Cache Model | `infrastructure/cache/models/CachePost.java` | 1:1 flat mirror of `post` table |
| Repository | `repository/implementation/PostRepository.java` | `findPostIdByTeamIdAndPostIdLessThanOrderByPostIdDesc`, `getPostsByPostIdIn` |
| Entity | `models/Post.java` | MySQL `post` table: `KEY idx_post_team_id_status (team_id, post_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/posts`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/posts` | No | `X-User-Id`, `X-Membership-Id` | `?cursorPostId={snowflakeId}` (optional) | `200 OK` -> `List<PostResponse>` (page size `40`) |
| `GET` | `/api/v1/teams/{teamId}/posts/{postId}` | No | `X-User-Id`, `X-Membership-Id` | — | `200 OK` -> `PostResponse` |
| `POST` | `/api/v1/teams/{teamId}/posts` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `CreatePostRequest(title, description)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `UpdatePostRequest(title, description)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`PostRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_POST_INDEX` | `peacockxt:team:{teamId}:post_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `POST_DATA` | `peacockxt:post:{postId}` | `VALUE` (`CachePost`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Policy Rules (`PostPolicy`)

- **`validateCanReadPost`:** User exists, team exists, membership exists, `membership.teamId == teamId`, `membership.userId == userId`.
- **Additional `getPostDetail` Guard (`ReadPostService`):** Rejects if `post == null`, `!teamId.equals(post.getTeamId())` (cross-team IDOR guard), or `"DELETED".equals(post.getStatus())`.
- **`validateCanCreatePost`:** User exists, team exists, `!teamPermission.isReader(membershipId, userId)`.
- **`validateCanUpdatePost`:** User exists, team exists, not `READER`, post exists, `post.createBy == updaterId` (creator only).
- **`validateCanDeletePost`:** User exists, team exists, not `READER`, post exists, `isCreator || teamPermission.isTeamAdmin(membershipId, updaterId)`.

---

## 5. Internal Execution Flows

### 5.1 List Team Posts (`ReadPostService.getPosts`)
- Constants: `limit = 40`, `cacheLimit = 500`.
1. Validates via `postPolicy.validateCanReadPost`.
2. Calls `postRedisDao.getPostIdsBeforeCursor(teamId, cursorPostId, 40)`.
   - Miss & `cursorPostId == null`: queries MySQL top `500` non-deleted post IDs (using `idx_post_team_id_status`), calls `postRedisDao.savePostIndexes(dbIds, teamId)`, takes top `40`.
   - Miss & `cursorPostId != null`: queries MySQL `40` non-deleted IDs `< cursorPostId` without writing to ZSET.
3. Hydrates via `getPostsBatch` -> Map pool -> MySQL `getPostsByPostIdIn` -> `savePostBatch`.
4. Returns `List<PostResponse>` skipping any `status == "DELETED"` entries.

### 5.2 Create / Update / Delete Post
- **Create (`CreatePostService`):** Persists `Post(status="DEFAULT")` -> dispatches `CREATE_POST` to `/topic/team.{teamId}` -> `afterCommit()` calls `postRedisDao.savePost(teamId, cachePost)` (`POST_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` on `TEAM_POST_INDEX`).
- **Update (`UpdatePostService`):** Updates `title`, `description`, `status="UPDATED"`, `updateAt` -> dispatches `UPDATE_POST` to `/topic/team.{teamId}` -> `afterCommit()` calls `postRedisDao.deletePostData(postId)`.
- **Delete (`DeletePostService`):** Sets `status="DELETED"`, `updateAt` -> dispatches `DELETE_POST` to `/topic/team.{teamId}` -> `afterCommit()` runs three `safeInvalidate` operations:
  1. `postRedisDao.deletePostData(postId)` (`DEL POST_DATA`)
  2. `postRedisDao.deletePostIndex(teamId, postId)` (`ZREM TEAM_POST_INDEX`)
  3. `commentRedisDao.deletePostCommentIndex(postId)` (`DEL POST_COMMENT_INDEX`)

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`PostPayload`) |
| :--- | :--- | :--- | :--- |
| `CreatePostService` | `CREATE_POST` | `/topic/team.{teamId}` | `postId`, `title`, `description`, `status`, `createAt`, `createBy`, `updateAt`, `updateBy`, `teamId` |
| `UpdatePostService` | `UPDATE_POST` | `/topic/team.{teamId}` | `postId`, `teamId`, `updateBy`, `updateAt`, `createAt`, `title`, `description` |
| `DeletePostService` | `DELETE_POST` | `/topic/team.{teamId}` | `postId`, `teamId` |
