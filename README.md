# asset-service

A1 Core manages item definitions, inventory, User Locks and administrator grants. It also supports internal issuance, debit and balance queries for temporary currencies.

Built with Gradle 9.7.0, Kotlin 2.4.21, Spring Boot 4.2.0, JVM 25, PostgreSQL (Flyway), and Kafka.

## A1 Core Scope

### Included in A1 Core
- **Service skeleton**: Spring Boot 4.2.0 WebMVC + JDBC + Flyway + OAuth2 Resource Server + Kafka producer setup, with `ktlint` (1.8.0), `detekt` (1.23.8), and `kover` (0.9.11, minimum 80% coverage).
- **Flyway V1 schema** (`src/main/resources/db/migration/V1__asset_core.sql`):
  - `item_definition`, `inventory_item`, `item_ledger_entry`
  - `currency_definition`, `wallet_balance`, `wallet_ledger_entry`
  - `idempotency_record`, `admin_audit_record`, `wallet_audit_record`, `outbox_event`
- **Item definition & inventory queries** (instance-only `INSTANCE` in phase 1, D-V41-102):
  - `GET /api/v1/me/inventory`: cursor-paginated list of the authenticated user's items (defaults to `AVAILABLE` and `RESERVED`; `CONSUMED` requires explicit `status=CONSUMED`).
  - `GET /api/v1/me/inventory/{itemId}`: single owned item lookup (returns `404` for both non-existent and unowned items).
- **User Lock**:
  - `POST /api/v1/me/inventory/{itemId}/lock`: sets User Lock on `AVAILABLE` or `RESERVED` items (`409 ASSET_ITEM_NOT_LOCKABLE` for `CONSUMED`).
  - `DELETE /api/v1/me/inventory/{itemId}/lock`: clears User Lock while preserving System Lock and definition policies.
- **Admin Item Grant** (feature-flagged, default OFF per D-V41-99):
  - `POST /api/v1/admin/items/grants`: grants a single item instance from the server-configured `allowed-definition-ids` allowlist using `Idempotency-Key` (UUID v7). Returns `409 ASSET_FEATURE_DISABLED` when disabled without persisting side effects, audit records, or idempotency entries.
- **Flyway V1 database safeguards**
  - PostgreSQL triggers call `asset_prevent_mutation()` to reject updates and deletes on `item_ledger_entry`, `admin_audit_record`, `wallet_ledger_entry` and `wallet_audit_record`.
  - CHECK constraints bound available and reserved amounts in wallet balances and post-entry snapshots to 0 through 9,007,199,254,740,991. SQL integration tests compare balances with summed ledger deltas after concurrent debits and a virtual zero transfer. The CHECK constraints alone do not enforce that cross-table invariant.
- **Idempotency store**:
  - Scoped to `(caller_id, operation, idempotency_key)` with PostgreSQL transaction-scoped advisory locks (`pg_try_advisory_xact_lock`), returning `409 IDEMPOTENCY_REQUEST_IN_PROGRESS` on concurrent duplicate execution and `422 IDEMPOTENCY_KEY_MISMATCH` on payload hash mismatch.
- **Audit logging**:
  - **V41-C2 Admin Audit** (`admin_audit_record`): append-only, codes and IDs only (operational free-text `note` is never copied into audit records).
- **Transactional outbox relay skeleton**:
  - `outbox_event` table and relay scaffold prepared for future CloudEvents publishing.

### Internal wallets

Service tokens require the scope for each route. User tokens are rejected.

| Route | Scope |
| --- | --- |
| `POST /api/v1/internal/wallets/issuances` | `asset.wallet:issue` |
| `POST /api/v1/internal/wallets/debits` | `asset.wallet:debit` |
| `GET /api/v1/internal/users/{userId}/wallet/balances` | `asset.wallet:read` |

Only `tmp-` currencies are exposed. Mutations require an exact client, currency and reason match in
`asset.wallet.issuance-permissions` or `asset.wallet.debit-permissions`. Both lists default to empty.
Successful mutations commit the balance, ledger entry, audit record and idempotency result together.
An insufficient debit records the rejection for replay without creating a balance row.

### Explicitly Deferred (Out of A1 Core PR)
- **A2 opening reservation APIs**: reservation, confirmation, release, and compensation flows defined in `asset-opening-v0.1.0`.
- **auth-service scope registration**: registering `asset.inventory:read`, `asset.inventory:write`, `asset.item:grant`, `asset.wallet:issue`, `asset.wallet:debit`, and `asset.wallet:read` scopes and client allowlists in `auth-service`.
- **Kafka topic/ACL & platform-common envelope (AD7)**: topic creation, broker ACLs, and CloudEvents envelope alignment (`asset.transaction.events`, `asset.item.granted.v1`).
- **web-bff relay**: BFF route wiring and response proxying.
- **Data migration**: legacy `POINT` migration (`E6-02`) and disposal of temporary `tmp-*` test currency records.
- **CI workflow**: `.github/workflows/ci.yml` is intentionally deferred from this PR.

## Contracts

| Contract | Location | Purpose |
| --- | --- | --- |
| OpenAPI 3.1 (`asset-core-v0.1.0`) | `contracts/openapi/asset-core.openapi.yaml` | HTTP endpoints, component schemas, error codes |
| V41-C2 Admin Audit Schema | `contracts/schemas/admin-audit-record.schema.json` | JSON Schema Draft 2020-12 for admin audit records |
| RFC 9457 Problem Details | `com.github.teamjegl:common-contracts:1.7.0` (`/schemas/problem-details.schema.json`) | Standard Team-JEGL error payload validation |

## Configuration & Feature Flags

Admin grant and wallet flags default to `false` (OFF), and allowlists default to empty. Base currency uses internal code `POINT` with display name `G` per D-V41-116.

| Property | Environment Variable | Default | Notes |
| --- | --- | --- | --- |
| `asset.security.issuer` | `ASSET_JWT_ISSUER` | *(required)* | OIDC JWT issuer URI |
| `asset.security.jwk-set-uri` | `ASSET_JWT_JWK_SET_URI` | `""` | Optional JWKS URI override |
| `asset.security.audience` | `ASSET_JWT_AUDIENCE` | `asset-service` | Expected JWT `aud` claim |
| `asset.kafka.enabled` | `ASSET_KAFKA_ENABLED` | `true` | Enables outbox Kafka relay |
| `asset.admin-item-grant.enabled` | `ASSET_ADMIN_ITEM_GRANT_ENABLED` | `false` | Feature flag `asset.admin-item-grant` (D-V41-99); default OFF |
| `asset.admin-item-grant.allowed-definition-ids` | `ASSET_GRANT_ALLOWED_DEFINITION_IDS` | `""` *(empty)* | Comma-separated UUID v7 allowlist of grantable item definitions |
| `asset.currency.default-code` | `ASSET_DEFAULT_CURRENCY_CODE` | `POINT` | Base internal currency code (D-V41-116) |
| `asset.currency.default-display-name` | `ASSET_DEFAULT_CURRENCY_DISPLAY_NAME` | `G` | Base currency display name (D-V41-116 / Q-26) |
| `asset.wallet.internal-api.enabled` | `ASSET_WALLET_INTERNAL_API_ENABLED` | `false` | Internal wallet API; default OFF |
| `asset.wallet.real-currency-transfer.enabled` | `ASSET_WALLET_REAL_CURRENCY_TRANSFER_ENABLED` | `false` | Feature flag for real-currency transfer (D-V41-118); default OFF (0-amount virtual ledger only) |
| `spring.datasource.hikari.maximum-pool-size` | `ASSET_DB_MAX_POOL_SIZE` | `5` | HikariCP max connection pool size |

## Pending Policy Decisions (`x-pending-decision`)

Pending decisions are represented via configuration/flags rather than hardcoded domain rules:

- **`Q-26`**: Final official currency identifiers and mapping from temporary `tmp-*` currency IDs. Internal code `POINT` with display name `G` is confirmed (D-V41-116); formal non-`POINT` currency IDs remain pending.
- **`Q-36`**: Issuance authorization and quota policies (`ASSET_ISSUANCE_QUOTA_EXCEEDED`), reservation expiration/auto-release rules (`expiresAt` remains `null` in phase 1 per D-V41-100), and real-currency transfer policy (remains OFF per D-V41-118).
- **`D-B16`**: Platform administrator role and OAuth2 scope mapping for admin endpoints.
- **`AD7`**: Kafka topic naming, ACL provisioning, and `platform-common` CloudEvents envelope standardization for asset events.

## Build & Verification

Requires JDK 25 (`JAVA_HOME=~/.local/jdk/25`). Integration tests use Testcontainers (PostgreSQL) and require Docker; contract and unit tests (`ContractSchemaTest`) run without Docker.

```bash
# Run full verification (ktlintCheck, detekt, test, koverVerify)
JAVA_HOME=~/.local/jdk/25 ./gradlew check

# Run static analysis and contract schema unit tests without Docker
JAVA_HOME=~/.local/jdk/25 ./gradlew --no-daemon -Dkotlin.daemon.enabled=false \
  ktlintCheck detekt test --tests com.github.teamjegl.asset.ContractSchemaTest
```

> **Note**: `.github/workflows/ci.yml` is deferred from this PR and will be introduced in a separate workflow change.

## A2 opening reservations (isolated)

Implements the six POST commands from ai-team `0ccf8d5`, asset-opening-v0.1.0, with the
phase-one limits in asset-core-v0.1.0 and D-V41-100/101. The HTTP routes remain denied by
AssetSecurity. There is no production OpeningAccess resolver or client grant. Isolated
MVC tests supply a test caller. Enabling access requires separate approval for clients,
settlement vs compensation scopes and the service-to-SYSTEM principal mapping.

Reserve and fence serialize on one opening row. The reservation owns an explicit inventory
lock. Confirmation checks the reserved version, owner, definition, usability and locks again.
Release preserves the user lock. No expiry or automatic release runs. Only actual reserve,
confirm and release transitions append item ledger, transition history and
`asset.reservation.changed.v1` outbox records in the same transaction as the result.
Absence is observational. Replaying a historical result does not report current state.

Compensation while RESERVED returns 409 without recording a terminal result or opening an
approval case. Only the request fingerprint is bound under the reservation lock. The same
key and body are evaluated again after confirmation (202), while changed input returns 422.
A RELEASED reservation still produces a definitive, replayable rejection.

A confirmed reservation has at most one pending compensation case. Repeated matching requests
return 202 without a terminal result, approval decision, payout or event. The reason is
fingerprinted, never copied into audit or event data. Approval rules, compensation form,
audit retention and operational activation remain pending. No 200 compensation path is active.

Run `./gradlew check` on JDK 25 with Docker. OpeningTest uses PostgreSQL, isolated MVC
and a mock Kafka producer for acknowledgement loss. Broker and Community integration are separate.
