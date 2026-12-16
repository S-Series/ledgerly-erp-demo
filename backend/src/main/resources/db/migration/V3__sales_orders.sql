-- Sales orders, shipments and returns.
--
-- An order is never deleted and a posted shipment or return is never changed: mistakes are
-- corrected by a cancellation, a close or a return, each of which leaves its own record.
-- Several rules are repeated here as constraints, policies and grants so that they hold
-- even if application code is wrong.

-- Gap-free document numbers, one counter per tenant, document type and year. The counter
-- row is locked by the transaction that takes a number and released at its commit or
-- rollback, so a rolled-back document gives its number back.
CREATE TABLE document_sequences (
    tenant_id  uuid NOT NULL REFERENCES tenants (id),
    doc_type   text NOT NULL CHECK (doc_type IN ('SO', 'SH', 'RT')),
    year       integer NOT NULL CHECK (year BETWEEN 2000 AND 9999),
    last_value bigint NOT NULL CHECK (last_value > 0),
    PRIMARY KEY (tenant_id, doc_type, year)
);

CREATE TABLE sales_orders (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid NOT NULL REFERENCES tenants (id),
    order_no         text NOT NULL CHECK (length(order_no) BETWEEN 1 AND 40),
    customer_id      uuid NOT NULL,
    warehouse_id     uuid NOT NULL,
    status           text NOT NULL DEFAULT 'DRAFT' CHECK (status IN
                         ('DRAFT', 'PENDING_APPROVAL', 'CONFIRMED', 'PARTIALLY_SHIPPED', 'SHIPPED', 'CLOSED', 'CANCELLED')),
    -- Copied from the tenant when the draft is saved; later changes to the tenant do not reach the order.
    currency         char(3) NOT NULL,
    tax_rate_bps     integer NOT NULL CHECK (tax_rate_bps BETWEEN 0 AND 10000),
    -- Minor currency units.
    subtotal         bigint NOT NULL CHECK (subtotal >= 0),
    tax              bigint NOT NULL CHECK (tax >= 0),
    total            bigint NOT NULL,
    note             text CHECK (length(note) <= 500),
    -- Why the last submission needed approval, e.g. 'ORDER_LIMIT,CREDIT_LIMIT'; NULL if it did not.
    approval_reasons text CHECK (length(approval_reasons) <= 100),
    created_by       uuid NOT NULL REFERENCES app_users (id),
    submitted_by     uuid REFERENCES app_users (id),
    submitted_at     timestamptz,
    approved_by      uuid REFERENCES app_users (id),
    approved_at      timestamptz,
    rejection_reason text CHECK (length(rejection_reason) <= 200),
    -- Reason of the cancellation or close.
    close_reason     text CHECK (length(close_reason) <= 200),
    closed_at        timestamptz,
    version          integer NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, order_no),
    UNIQUE (tenant_id, id),
    CHECK (total = subtotal + tax),
    CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    -- Segregation of duties: whoever wrote or submitted the order cannot be its approver.
    CHECK (approved_by IS NULL OR (approved_by <> created_by AND approved_by IS DISTINCT FROM submitted_by)),
    CHECK (status NOT IN ('CANCELLED', 'CLOSED') OR coalesce(length(close_reason), 0) > 0),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customers (tenant_id, id),
    FOREIGN KEY (tenant_id, warehouse_id) REFERENCES warehouses (tenant_id, id)
);
CREATE INDEX sales_orders_list_idx ON sales_orders (tenant_id, created_at DESC, id DESC);
CREATE INDEX sales_orders_customer_idx ON sales_orders (tenant_id, customer_id, status);

-- sku, item_name, unit and unit_price are copies taken when the line is written. An item
-- appears at most once per order, which also fixes the order in which stock rows are locked.
CREATE TABLE sales_order_lines (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid NOT NULL REFERENCES tenants (id),
    order_id     uuid NOT NULL,
    line_no      integer NOT NULL CHECK (line_no > 0),
    item_id      uuid NOT NULL,
    sku          text NOT NULL,
    item_name    text NOT NULL,
    unit         text NOT NULL,
    unit_price   bigint NOT NULL CHECK (unit_price >= 0),
    quantity     bigint NOT NULL CHECK (quantity > 0),
    line_total   bigint NOT NULL,
    reserved_qty bigint NOT NULL DEFAULT 0 CHECK (reserved_qty >= 0),
    shipped_qty  bigint NOT NULL DEFAULT 0 CHECK (shipped_qty >= 0),
    returned_qty bigint NOT NULL DEFAULT 0 CHECK (returned_qty >= 0),
    UNIQUE (tenant_id, order_id, line_no),
    UNIQUE (tenant_id, order_id, item_id),
    UNIQUE (tenant_id, order_id, id),
    CHECK (line_total = unit_price * quantity),
    CHECK (shipped_qty <= quantity),
    CHECK (reserved_qty + shipped_qty <= quantity),
    CHECK (returned_qty <= shipped_qty),
    FOREIGN KEY (tenant_id, order_id) REFERENCES sales_orders (tenant_id, id),
    FOREIGN KEY (tenant_id, item_id) REFERENCES items (tenant_id, id)
);

-- Posted documents: the app role gets INSERT and SELECT, never UPDATE or DELETE.
CREATE TABLE shipments (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    shipment_no     text NOT NULL CHECK (length(shipment_no) BETWEEN 1 AND 40),
    order_id        uuid NOT NULL,
    idempotency_key uuid NOT NULL,
    request_hash    text NOT NULL,
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, shipment_no),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, id, order_id),
    FOREIGN KEY (tenant_id, order_id) REFERENCES sales_orders (tenant_id, id)
);
CREATE INDEX shipments_order_idx ON shipments (tenant_id, order_id, created_at);

-- order_id is repeated so that the two foreign keys together guarantee that a shipment
-- line belongs to a line of the very order its shipment was posted for.
CREATE TABLE shipment_lines (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     uuid NOT NULL REFERENCES tenants (id),
    shipment_id   uuid NOT NULL,
    order_id      uuid NOT NULL,
    order_line_id uuid NOT NULL,
    quantity      bigint NOT NULL CHECK (quantity > 0),
    UNIQUE (tenant_id, shipment_id, order_line_id),
    UNIQUE (tenant_id, shipment_id, id),
    FOREIGN KEY (tenant_id, shipment_id, order_id) REFERENCES shipments (tenant_id, id, order_id),
    FOREIGN KEY (tenant_id, order_id, order_line_id) REFERENCES sales_order_lines (tenant_id, order_id, id)
);

CREATE TABLE sales_returns (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    return_no       text NOT NULL CHECK (length(return_no) BETWEEN 1 AND 40),
    order_id        uuid NOT NULL,
    shipment_id     uuid NOT NULL,
    reason          text NOT NULL CHECK (length(reason) BETWEEN 1 AND 200),
    idempotency_key uuid NOT NULL,
    request_hash    text NOT NULL,
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, return_no),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, id, shipment_id),
    FOREIGN KEY (tenant_id, shipment_id, order_id) REFERENCES shipments (tenant_id, id, order_id)
);
CREATE INDEX sales_returns_order_idx ON sales_returns (tenant_id, order_id, created_at);

CREATE TABLE sales_return_lines (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid NOT NULL REFERENCES tenants (id),
    return_id        uuid NOT NULL,
    shipment_id      uuid NOT NULL,
    shipment_line_id uuid NOT NULL,
    quantity         bigint NOT NULL CHECK (quantity > 0),
    UNIQUE (tenant_id, return_id, shipment_line_id),
    FOREIGN KEY (tenant_id, return_id, shipment_id) REFERENCES sales_returns (tenant_id, id, shipment_id),
    FOREIGN KEY (tenant_id, shipment_id, shipment_line_id) REFERENCES shipment_lines (tenant_id, shipment_id, id)
);
CREATE INDEX sales_return_lines_shipment_line_idx ON sales_return_lines (tenant_id, shipment_line_id);

-- SHIPMENT takes a positive quantity out of on_hand and out of reserved at once (only
-- reserved stock ships). RETURN puts a positive quantity back on hand.
ALTER TABLE stock_movements DROP CONSTRAINT stock_movements_type_check;
ALTER TABLE stock_movements ADD CONSTRAINT stock_movements_type_check
    CHECK (type IN ('RECEIPT', 'ADJUSTMENT', 'RESERVE', 'RELEASE', 'SHIPMENT', 'RETURN'));

-- The order timeline reads the audit rows of one document.
CREATE INDEX audit_log_target_idx ON audit_log (tenant_id, target_type, target_id, id);

ALTER TABLE document_sequences ENABLE ROW LEVEL SECURITY;
ALTER TABLE sales_orders ENABLE ROW LEVEL SECURITY;
ALTER TABLE sales_order_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE shipments ENABLE ROW LEVEL SECURITY;
ALTER TABLE shipment_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE sales_returns ENABLE ROW LEVEL SECURITY;
ALTER TABLE sales_return_lines ENABLE ROW LEVEL SECURITY;

CREATE POLICY document_sequences_select ON document_sequences FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY document_sequences_insert ON document_sequences FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY document_sequences_update ON document_sequences FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY sales_orders_select ON sales_orders FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY sales_orders_insert ON sales_orders FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id() AND status = 'DRAFT');
CREATE POLICY sales_orders_update ON sales_orders FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

-- Lines can be added or removed only while their order is a draft. After that the app
-- role can change nothing but the three progress counters (see the grants below).
CREATE POLICY sales_order_lines_select ON sales_order_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY sales_order_lines_insert ON sales_order_lines FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND EXISTS (
        SELECT 1 FROM sales_orders o
        WHERE o.tenant_id = sales_order_lines.tenant_id AND o.id = sales_order_lines.order_id AND o.status = 'DRAFT'));
CREATE POLICY sales_order_lines_update ON sales_order_lines FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY sales_order_lines_delete ON sales_order_lines FOR DELETE
    USING (tenant_id = app_tenant_id() AND EXISTS (
        SELECT 1 FROM sales_orders o
        WHERE o.tenant_id = sales_order_lines.tenant_id AND o.id = sales_order_lines.order_id AND o.status = 'DRAFT'));

CREATE POLICY shipments_select ON shipments FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY shipments_insert ON shipments FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY shipment_lines_select ON shipment_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY shipment_lines_insert ON shipment_lines FOR INSERT WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY sales_returns_select ON sales_returns FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY sales_returns_insert ON sales_returns FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY sales_return_lines_select ON sales_return_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY sales_return_lines_insert ON sales_return_lines FOR INSERT WITH CHECK (tenant_id = app_tenant_id());

GRANT SELECT ON document_sequences, sales_orders, sales_order_lines, shipments, shipment_lines,
    sales_returns, sales_return_lines TO ${appRole};
GRANT INSERT ON document_sequences TO ${appRole};
GRANT UPDATE (last_value) ON document_sequences TO ${appRole};
-- The number, the creator and the creation time of an order are fixed once written.
GRANT INSERT (tenant_id, order_no, customer_id, warehouse_id, currency, tax_rate_bps, subtotal, tax, total, note, created_by)
    ON sales_orders TO ${appRole};
GRANT UPDATE (customer_id, warehouse_id, currency, tax_rate_bps, subtotal, tax, total, note, status, approval_reasons,
    submitted_by, submitted_at, approved_by, approved_at, rejection_reason, close_reason, closed_at, version, updated_at)
    ON sales_orders TO ${appRole};
GRANT INSERT (tenant_id, order_id, line_no, item_id, sku, item_name, unit, unit_price, quantity, line_total)
    ON sales_order_lines TO ${appRole};
GRANT UPDATE (reserved_qty, shipped_qty, returned_qty) ON sales_order_lines TO ${appRole};
GRANT DELETE ON sales_order_lines TO ${appRole};
GRANT INSERT ON shipments, shipment_lines, sales_returns, sales_return_lines TO ${appRole};
