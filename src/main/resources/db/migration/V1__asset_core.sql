-- Asset Service A1 Core Schema
-- Invariants:
--   1. Append-only ledger and audit tables reject UPDATE and DELETE at the DB layer.
--   2. Wallet balances enforce available >= 0 and reserved >= 0 (<= 2^53 - 1) and match the sum of ledger deltas.
--   3. Item instances (INSTANCE only in phase 1, D-V41-102) track User Lock and System Lock independently.
--   4. Reservation expiry is nullable and always NULL in phase 1 (D-V41-100; Q-36 pending).

CREATE FUNCTION asset_prevent_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only; % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'check_violation';
END;
$$;

CREATE TABLE item_definition (
    id UUID PRIMARY KEY,
    code TEXT NOT NULL UNIQUE CHECK (code ~ '^[a-z][a-z0-9-]{1,63}$'),
    kind TEXT NOT NULL CHECK (kind IN ('ENTITLEMENT')),
    instance_type TEXT NOT NULL CHECK (instance_type IN ('INSTANCE')),
    default_binding TEXT NOT NULL CHECK (default_binding IN ('NONE', 'USER_BOUND')),
    effect_type TEXT CHECK (effect_type IS NULL OR effect_type IN ('CONSUMABLE')),
    target_domain TEXT CHECK (target_domain IS NULL OR target_domain ~ '^[a-z][a-z0-9.-]{1,63}$'),
    tradable BOOLEAN NOT NULL DEFAULT FALSE,
    exchangeable BOOLEAN NOT NULL DEFAULT FALSE,
    giftable BOOLEAN NOT NULL DEFAULT FALSE,
    sellable BOOLEAN NOT NULL DEFAULT FALSE,
    auctionable BOOLEAN NOT NULL DEFAULT FALSE,
    discardable BOOLEAN NOT NULL DEFAULT FALSE,
    usable BOOLEAN NOT NULL DEFAULT FALSE,
    transformable BOOLEAN NOT NULL DEFAULT FALSE,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (kind <> 'ENTITLEMENT' OR (effect_type IS NOT NULL AND target_domain IS NOT NULL))
);

CREATE TABLE inventory_item (
    id UUID PRIMARY KEY,
    owner_type TEXT NOT NULL CHECK (owner_type IN ('USER')),
    owner_id UUID NOT NULL,
    definition_id UUID NOT NULL REFERENCES item_definition (id),
    status TEXT NOT NULL CHECK (status IN ('AVAILABLE', 'RESERVED', 'CONSUMED')),
    binding TEXT NOT NULL CHECK (binding IN ('NONE', 'USER_BOUND')),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    user_locked BOOLEAN NOT NULL DEFAULT FALSE,
    system_locked BOOLEAN NOT NULL DEFAULT FALSE,
    reservation_purpose TEXT CHECK (reservation_purpose IS NULL OR reservation_purpose IN ('COMMUNITY_SPACE_OPENING')),
    reservation_expires_at TIMESTAMPTZ,
    acquired_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (
        (status = 'RESERVED' AND system_locked = TRUE AND reservation_purpose IS NOT NULL)
        OR (status <> 'RESERVED' AND system_locked = FALSE AND reservation_purpose IS NULL AND reservation_expires_at IS NULL)
    ),
    CHECK (
        (status = 'CONSUMED' AND consumed_at IS NOT NULL AND user_locked = FALSE)
        OR (status <> 'CONSUMED' AND consumed_at IS NULL)
    )
);

CREATE INDEX inventory_item_owner_page_idx
    ON inventory_item (owner_type, owner_id, acquired_at DESC, id DESC);
CREATE INDEX inventory_item_owner_status_page_idx
    ON inventory_item (owner_type, owner_id, status, acquired_at DESC, id DESC);

CREATE TABLE item_ledger_entry (
    id UUID PRIMARY KEY,
    entry_number BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    item_id UUID NOT NULL REFERENCES inventory_item (id),
    owner_type TEXT NOT NULL CHECK (owner_type IN ('USER')),
    owner_id UUID NOT NULL,
    definition_id UUID NOT NULL REFERENCES item_definition (id),
    action TEXT NOT NULL CHECK (action IN ('GRANT', 'USER_LOCK', 'USER_UNLOCK', 'RESERVE', 'CONFIRM', 'RELEASE')),
    actor_type TEXT NOT NULL CHECK (actor_type IN ('USER', 'GROUP', 'SYSTEM')),
    actor_id UUID NOT NULL,
    reason_code TEXT CHECK (reason_code IS NULL OR (reason_code ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(reason_code) <= 64)),
    item_version BIGINT NOT NULL CHECK (item_version >= 1),
    idempotency_key UUID,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX item_ledger_entry_item_idx
    ON item_ledger_entry (item_id, entry_number DESC);

CREATE TRIGGER item_ledger_entry_append_only
    BEFORE UPDATE OR DELETE ON item_ledger_entry
    FOR EACH ROW EXECUTE FUNCTION asset_prevent_mutation();

-- Multi-currency wallet core tables (D-V41-98, D-V41-116, D-V41-118).
-- Internal code POINT (display name G) and temporary tmp-* IDs are supported.
CREATE TABLE currency_definition (
    id TEXT PRIMARY KEY CHECK (id ~ '^(POINT|tmp-[a-z0-9]+(-[a-z0-9]+)*)$' AND length(id) <= 40),
    display_name TEXT NOT NULL CHECK (length(display_name) BETWEEN 1 AND 32),
    precision INT NOT NULL DEFAULT 0 CHECK (precision BETWEEN 0 AND 8),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE wallet_balance (
    owner_type TEXT NOT NULL CHECK (owner_type IN ('USER')),
    owner_id UUID NOT NULL,
    currency_id TEXT NOT NULL REFERENCES currency_definition (id),
    available BIGINT NOT NULL CHECK (available >= 0 AND available <= 9007199254740991),
    reserved BIGINT NOT NULL DEFAULT 0 CHECK (reserved >= 0 AND reserved <= 9007199254740991),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (owner_type, owner_id, currency_id)
);

CREATE TABLE wallet_ledger_entry (
    id UUID PRIMARY KEY,
    entry_number BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    owner_type TEXT NOT NULL CHECK (owner_type IN ('USER')),
    owner_id UUID NOT NULL,
    currency_id TEXT NOT NULL,
    entry_type TEXT NOT NULL CHECK (entry_type IN ('ISSUE', 'DEBIT', 'VIRTUAL_ZERO_TRANSFER')),
    available_delta BIGINT NOT NULL,
    reserved_delta BIGINT NOT NULL DEFAULT 0,
    available_after BIGINT NOT NULL CHECK (available_after >= 0 AND available_after <= 9007199254740991),
    reserved_after BIGINT NOT NULL CHECK (reserved_after >= 0 AND reserved_after <= 9007199254740991),
    caller_id TEXT NOT NULL CHECK (length(caller_id) BETWEEN 1 AND 255),
    idempotency_key UUID NOT NULL,
    reason_code TEXT NOT NULL CHECK (reason_code ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(reason_code) <= 64),
    cause_namespace TEXT NOT NULL CHECK (cause_namespace ~ '^[a-z][a-z0-9-]{1,39}$'),
    cause_type TEXT NOT NULL CHECK (cause_type ~ '^[a-z][a-z0-9-]{1,39}$'),
    cause_id TEXT NOT NULL CHECK (length(cause_id) BETWEEN 1 AND 128),
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (owner_type, owner_id, currency_id) REFERENCES wallet_balance (owner_type, owner_id, currency_id),
    UNIQUE (caller_id, entry_type, idempotency_key),
    CHECK (
        (entry_type = 'ISSUE' AND available_delta > 0 AND available_delta <= 9007199254740991 AND reserved_delta = 0)
        OR (entry_type = 'DEBIT' AND available_delta < 0 AND available_delta >= -9007199254740991 AND reserved_delta = 0)
        OR (entry_type = 'VIRTUAL_ZERO_TRANSFER' AND available_delta = 0 AND reserved_delta = 0)
    )
);

CREATE INDEX wallet_ledger_entry_wallet_idx
    ON wallet_ledger_entry (owner_type, owner_id, currency_id, entry_number DESC);

CREATE TRIGGER wallet_ledger_entry_append_only
    BEFORE UPDATE OR DELETE ON wallet_ledger_entry
    FOR EACH ROW EXECUTE FUNCTION asset_prevent_mutation();

-- Idempotency records scoped to (caller_id, operation, idempotency_key).
-- Stores committed successes and definitive rejections; transient/auth/flag errors are not stored.
CREATE TABLE idempotency_record (
    caller_id TEXT NOT NULL CHECK (length(caller_id) BETWEEN 1 AND 255),
    operation TEXT NOT NULL CHECK (operation ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(operation) <= 64),
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64),
    response_status INT NOT NULL CHECK (response_status BETWEEN 200 AND 599),
    error_code TEXT CHECK (error_code IS NULL OR (error_code ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(error_code) <= 64)),
    response_body TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (caller_id, operation, idempotency_key)
);

-- V41-C2 administrator audit records (append-only, codes and IDs only; no free text or tokens).
CREATE TABLE admin_audit_record (
    id UUID PRIMARY KEY,
    actor_type TEXT NOT NULL CHECK (actor_type IN ('USER', 'GROUP', 'SYSTEM')),
    actor_id UUID NOT NULL,
    action TEXT NOT NULL CHECK (action ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(action) <= 64),
    target_namespace TEXT NOT NULL CHECK (target_namespace ~ '^[a-z][a-z0-9-]{1,39}$'),
    target_type TEXT NOT NULL CHECK (target_type ~ '^[a-z][a-z0-9-]{1,39}$'),
    target_id TEXT NOT NULL CHECK (length(target_id) BETWEEN 1 AND 128),
    reason TEXT NOT NULL CHECK (reason ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(reason) <= 64),
    before_state TEXT CHECK (before_state IS NULL OR (before_state ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(before_state) <= 64)),
    after_state TEXT CHECK (after_state IS NULL OR (after_state ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(after_state) <= 64)),
    request_id UUID NOT NULL,
    correlation_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX admin_audit_record_target_idx
    ON admin_audit_record (target_namespace, target_type, target_id);

CREATE TRIGGER admin_audit_record_append_only
    BEFORE UPDATE OR DELETE ON admin_audit_record
    FOR EACH ROW EXECUTE FUNCTION asset_prevent_mutation();

-- Wallet ledger audit records (1:1 with committed wallet_ledger_entry, separate from V41-C2 per asset-core-v0.1.0).
CREATE TABLE wallet_audit_record (
    id UUID PRIMARY KEY,
    entry_id UUID NOT NULL UNIQUE REFERENCES wallet_ledger_entry (id),
    client_id TEXT NOT NULL CHECK (length(client_id) BETWEEN 1 AND 255),
    action TEXT NOT NULL CHECK (action IN ('WALLET_ISSUE', 'WALLET_DEBIT', 'WALLET_VIRTUAL_ZERO_TRANSFER')),
    owner_type TEXT NOT NULL CHECK (owner_type IN ('USER')),
    owner_id UUID NOT NULL,
    currency_id TEXT NOT NULL REFERENCES currency_definition (id),
    amount BIGINT NOT NULL CHECK (amount >= 0 AND amount <= 9007199254740991),
    reason_code TEXT NOT NULL CHECK (reason_code ~ '^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$' AND length(reason_code) <= 64),
    cause_namespace TEXT NOT NULL CHECK (cause_namespace ~ '^[a-z][a-z0-9-]{1,39}$'),
    cause_type TEXT NOT NULL CHECK (cause_type ~ '^[a-z][a-z0-9-]{1,39}$'),
    cause_id TEXT NOT NULL CHECK (length(cause_id) BETWEEN 1 AND 128),
    idempotency_key UUID NOT NULL,
    before_available BIGINT NOT NULL CHECK (before_available >= 0 AND before_available <= 9007199254740991),
    before_reserved BIGINT NOT NULL CHECK (before_reserved >= 0 AND before_reserved <= 9007199254740991),
    after_available BIGINT NOT NULL CHECK (after_available >= 0 AND after_available <= 9007199254740991),
    after_reserved BIGINT NOT NULL CHECK (after_reserved >= 0 AND after_reserved <= 9007199254740991),
    request_id UUID NOT NULL,
    correlation_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX wallet_audit_record_owner_idx
    ON wallet_audit_record (owner_type, owner_id, currency_id, recorded_at DESC);

CREATE TRIGGER wallet_audit_record_append_only
    BEFORE UPDATE OR DELETE ON wallet_audit_record
    FOR EACH ROW EXECUTE FUNCTION asset_prevent_mutation();

-- Transactional outbox for CloudEvents publishing (ready for future asset.transaction.events / AD7).
CREATE TABLE outbox_event (
    id UUID PRIMARY KEY,
    sequence_number BIGINT GENERATED ALWAYS AS IDENTITY,
    topic TEXT NOT NULL,
    partition_key TEXT NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ
);

CREATE INDEX outbox_event_pending_idx
    ON outbox_event (sequence_number)
    WHERE published_at IS NULL;
