# NexusDB API v1

Interactive Swagger UI is served at `/swagger-ui.html`. The generated OpenAPI document is available at `/v3/api-docs`. The application exposes Actuator at `/actuator/health` and `/actuator/health/readiness`.

| Method and path | Request and result |
|---|---|
| POST `/api/v1/auth/register` | JSON `username` and `password`. Creates a USER and returns 201. |
| POST `/api/v1/auth/login` | Same JSON. Returns `accessToken`, `tokenType`, and `expiresIn`. |
| POST `/api/v1/objects` | JSON `name`. Returns 201, an object UUID, Location and the initial ETag `"empty"`. |
| GET `/api/v1/objects` | Lists visible objects. Supports zero-based `page`, `size` from 1–100, and optional lowercase name-substring search in `q`. Ownership and search filters apply before pagination. |
| GET `/api/v1/objects/{id}` | Returns object metadata and its current ETag. |
| POST `/api/v1/objects/{id}/versions` | Raw `application/octet-stream` body. Required `If-Match`. Optional `X-Filename` and `X-Commit-Message`. Returns 201 and the new ETag. |
| GET `/api/v1/objects/{id}/versions` | Lists versions newest first using the same pagination parameters. |
| GET `/api/v1/objects/{id}/versions/{versionId}/content` | Returns the verified binary, content length, version ETag and attachment filename. |
| POST `/api/v1/objects/{id}/rollback` | JSON `versionId` and optional `message`. Required `If-Match`. Returns 201 and the new version ETag. |
| GET `/api/v1/objects/{id}/diff` | Query parameters `before` and `after` are version UUIDs. Returns positional classifications without chunk IDs. |

Send `Authorization: Bearer <accessToken>` on object routes. USER accounts see only objects they own, with the same 404 for an absent or inaccessible resource. ADMIN accounts have access to all objects. Public registration assigns USER. An operator may promote an account in PostgreSQL by updating `accounts.role` to `ADMIN` for that account; the new role appears on the next login. Existing access tokens retain their issued claims until expiration.

Usernames use 3–64 lowercase ASCII letters, digits, underscores or hyphens and must start with a letter or digit. Object names follow the same pattern with a minimum length of one. Passwords must be at least 12 characters and at most 72 UTF-8 bytes. Tokens expire after 15 minutes by default. Configure TLS at a trusted reverse proxy before exposing the service beyond loopback.

An object head ETag is a quoted UUID or `"empty"`. Pass the exact strong tag obtained from the server. A missing `If-Match` yields 428. A nonmatching tag, including a concurrent lost update, yields 412. Duplicate object names for the same owner and duplicate usernames yield 409. Invalid requests yield 400, invalid authentication yields 401, and oversized uploads yield 413. Errors use RFC 9457 Problem Details with a status and request instance. Successful version metadata exposes a whole-file SHA-256 for verification. Chunk identifiers and physical storage accounting are private to operators.

List responses contain `items`, `page`, `size`, and `hasMore`. Offset pages are ordered deterministically for a stable dataset. Concurrent writes can shift later pages.

## Rate and transfer limits

Registration and login share a rate budget per source IP. Authenticated object requests have a rate budget per account. A full budget, transfer queue, or account transfer allocation can produce 429 with a Retry-After header. When Redis is unavailable, new login and registration return 503 with Retry-After. Existing bearer sessions use a smaller in-process limit and still require PostgreSQL authorization.

An ADMIN token is required for `/actuator/metrics` and `/actuator/reconciliation`. Reconciliation is read-only and its output is intended for the storage operator. See the [recovery ADR](adr/0004-generation-scoped-cache-and-recovery.md).
