-- Master data (customers, items, warehouses) and the stock ledger.
--
-- Stock is kept twice on purpose: stock_movements is the append-only history and
-- stock_balances is the current figure that concurrent writers compete on. Both are
-- written in the same transaction, so the balance always equals the sum of its movements.
--
-- Every parent has UNIQUE (tenant_id, id) and every child references (tenant_id, x_id).
-- A row therefore cannot point at another tenant's row even if a policy were wrong.

CREATE TABLE customers (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid NOT NULL REFERENCES tenants (id),
    code         text NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9-]{0,29}$'),
    name         text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    -- Minor currency units, like every amount in this schema.
    credit_limit bigint NOT NULL DEFAULT 0 CHECK (credit_limit >= 0),
    status       text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),
    version      integer NOT NULL DEFAULT 0,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id)
);

CREATE TABLE items (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants (id),
    sku        text NOT NULL CHECK (sku ~ '^[A-Z0-9][A-Z0-9-]{0,29}$'),
    name       text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    unit       text NOT NULL CHECK (length(unit) BETWEEN 1 AND 20),
    unit_price bigint NOT NULL DEFAULT 0 CHECK (unit_price >= 0),
    status     text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),
    version    integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, sku),
    UNIQUE (tenant_id, id)
);

CREATE TABLE warehouses (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants (id),
    code       text NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9-]{0,29}$'),
    name       text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    version    integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id)
);

-- Current stock per item and warehouse. The CHECKs are the last line of defence: even a
-- wrong UPDATE cannot commit negative stock or a reservation larger than what is on hand.
CREATE TABLE stock_balances (
    tenant_id    uuid NOT NULL REFERENCES tenants (id),
    item_id      uuid NOT NULL,
    warehouse_id uuid NOT NULL,
    on_hand      bigint NOT NULL DEFAULT 0 CHECK (on_hand >= 0),
    reserved     bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, item_id, warehouse_id),
    CHECK (reserved <= on_hand),
    FOREIGN KEY (tenant_id, item_id) REFERENCES items (tenant_id, id),
    FOREIGN KEY (tenant_id, warehouse_id) REFERENCES warehouses (tenant_id, id)
);

-- Append-only: the app role gets INSERT and SELECT, never UPDATE or DELETE.
-- RECEIPT and ADJUSTMENT change on_hand by a signed quantity; RESERVE and RELEASE move
-- reserved by a positive quantity. Shipment types arrive with orders in a later migration.
CREATE TABLE stock_movements (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    item_id         uuid NOT NULL,
    warehouse_id    uuid NOT NULL,
    type            text NOT NULL CHECK (type IN ('RECEIPT', 'ADJUSTMENT', 'RESERVE', 'RELEASE')),
    quantity        bigint NOT NULL CHECK (quantity <> 0),
    on_hand_after   bigint NOT NULL,
    reserved_after  bigint NOT NULL,
    reason          text CHECK (length(reason) <= 200),
    reference_type  text CHECK (length(reference_type) <= 40),
    reference_id    text CHECK (length(reference_id) <= 80),
    -- The caller's key for this attempt. A retry with the same key finds this row instead
    -- of moving stock twice; request_hash tells a retry from a different request.
    idempotency_key uuid NOT NULL,
    request_hash    text NOT NULL,
    actor_user_id   uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, idempotency_key),
    CHECK (type = 'ADJUSTMENT' OR quantity > 0),
    CHECK (type <> 'ADJUSTMENT' OR coalesce(length(reason), 0) > 0),
    CHECK (on_hand_after >= 0 AND reserved_after >= 0 AND reserved_after <= on_hand_after),
    FOREIGN KEY (tenant_id, item_id) REFERENCES items (tenant_id, id),
    FOREIGN KEY (tenant_id, warehouse_id) REFERENCES warehouses (tenant_id, id)
);
CREATE INDEX stock_movements_tenant_idx ON stock_movements (tenant_id, id DESC);
CREATE INDEX stock_movements_balance_idx ON stock_movements (tenant_id, item_id, warehouse_id, id DESC);

ALTER TABLE customers ENABLE ROW LEVEL SECURITY;
ALTER TABLE items ENABLE ROW LEVEL SECURITY;
ALTER TABLE warehouses ENABLE ROW LEVEL SECURITY;
ALTER TABLE stock_balances ENABLE ROW LEVEL SECURITY;
ALTER TABLE stock_movements ENABLE ROW LEVEL SECURITY;

CREATE POLICY customers_select ON customers FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY customers_insert ON customers FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY customers_update ON customers FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY items_select ON items FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY items_insert ON items FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY items_update ON items FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY warehouses_select ON warehouses FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY warehouses_insert ON warehouses FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY warehouses_update ON warehouses FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY stock_balances_select ON stock_balances FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY stock_balances_insert ON stock_balances FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY stock_balances_update ON stock_balances FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY stock_movements_select ON stock_movements FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY stock_movements_insert ON stock_movements FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND actor_user_id = app_user_id());

-- Codes and SKUs are fixed once created: documents will refer to them.
GRANT SELECT ON customers, items, warehouses, stock_balances, stock_movements TO ${appRole};
GRANT INSERT (tenant_id, code, name, credit_limit) ON customers TO ${appRole};
GRANT UPDATE (name, credit_limit, status, version, updated_at) ON customers TO ${appRole};
GRANT INSERT (tenant_id, sku, name, unit, unit_price) ON items TO ${appRole};
GRANT UPDATE (name, unit, unit_price, status, version, updated_at) ON items TO ${appRole};
GRANT INSERT (tenant_id, code, name) ON warehouses TO ${appRole};
GRANT UPDATE (name, version, updated_at) ON warehouses TO ${appRole};
GRANT INSERT (tenant_id, item_id, warehouse_id) ON stock_balances TO ${appRole};
GRANT UPDATE (on_hand, reserved, updated_at) ON stock_balances TO ${appRole};
GRANT INSERT ON stock_movements TO ${appRole};
