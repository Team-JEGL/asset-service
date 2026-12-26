-- The opening row is also the serialization point before a reservation exists.
CREATE TABLE asset_opening (
    opening_id UUID PRIMARY KEY,
    caller_id TEXT NOT NULL,
    fenced BOOLEAN NOT NULL DEFAULT FALSE,
    reservation_id UUID UNIQUE,
    item_id UUID REFERENCES inventory_item(id),
    holder_id UUID,
    reserved_version BIGINT,
    status TEXT CHECK (status IN ('RESERVED','CONFIRMED','RELEASED')),
    CHECK (num_nonnulls(reservation_id,item_id,holder_id,reserved_version,status) IN (0,5)),
    CHECK (NOT fenced OR reservation_id IS NULL)
);

CREATE UNIQUE INDEX one_active_opening_per_item ON asset_opening(item_id) WHERE status = 'RESERVED';

-- Keep the identity of the exact system lock, independent of User Lock changes.
ALTER TABLE inventory_item ADD COLUMN opening_lock UUID UNIQUE REFERENCES asset_opening(reservation_id);

CREATE TABLE opening_transition (
    ledger_id UUID PRIMARY KEY REFERENCES item_ledger_entry(id),
    reservation_id UUID NOT NULL REFERENCES asset_opening(reservation_id),
    client_id TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('RESERVED','CONFIRMED','RELEASED')),
    UNIQUE(reservation_id,status)
);
CREATE TRIGGER opening_transition_append_only BEFORE UPDATE OR DELETE ON opening_transition
    FOR EACH ROW EXECUTE FUNCTION asset_prevent_mutation();

-- D-V41-101: a pending case is not a decision or a terminal idempotency result.
CREATE TABLE opening_pending_approval (
    approval_id UUID PRIMARY KEY,
    reservation_id UUID NOT NULL UNIQUE REFERENCES asset_opening(reservation_id),
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
