-- Phase 5: card payments through a payment gateway (Toss Payments, test mode).
--
-- A second way for money to arrive. A bank deposit is reported to us after the fact; a gateway
-- payment is one we start ourselves: we create an attempt for an invoice, the customer
-- authenticates with the gateway, and we ask the gateway to confirm. Everything behind that
-- point (receipt, application, journal entry) is the path phase 4 built.

-- ---------------------------------------------------------------------------------------------
-- Where gateway money stands until the gateway pays it out
-- ---------------------------------------------------------------------------------------------
-- A confirmed card payment is not money in the bank yet: the gateway holds it and pays it out
-- later, less its fee. It is therefore booked to a clearing account of its own, not to 1100.
INSERT INTO accounts (tenant_id, code, name, type, normal_side)
SELECT DISTINCT a.tenant_id, '1150', 'PG 미수금(정산 대기)', 'ASSET', 'DEBIT' FROM accounts a
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Payment attempts
-- ---------------------------------------------------------------------------------------------
-- One try at paying one invoice through the gateway. The amount is decided by the server when
-- the attempt is created and never changes; the browser only carries order_id to the gateway
-- and back. order_id is unique in the whole system, because it is how a webhook, which names
-- no tenant, finds the tenant.
--   READY             created; the customer has not come back from the gateway yet
--   CONFIRMING        we have asked (or are about to ask) the gateway to confirm; the outcome
--                     is not recorded yet. A crash here is repaired by asking the gateway again.
--   DONE              confirmed and booked as a receipt
--   PARTIAL_CANCELED  part of the money was returned through the gateway
--   CANCELED          all of it was returned
--   FAILED            the gateway refused the payment
--   EXPIRED           nobody completed it in time
--   REVIEW            the gateway's record contradicts ours (other amount, currency or key);
--                     nothing further is booked until a person has looked
CREATE TABLE payment_attempts (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          uuid NOT NULL REFERENCES tenants (id),
    gateway            text NOT NULL CHECK (gateway IN ('TOSS')),
    invoice_id         uuid NOT NULL,
    order_id           text NOT NULL UNIQUE CHECK (order_id ~ '^[A-Za-z0-9_=-]{6,64}$'),
    order_name         text NOT NULL CHECK (length(order_name) BETWEEN 1 AND 100),
    amount             bigint NOT NULL CHECK (amount > 0),
    currency           char(3) NOT NULL,
    status             text NOT NULL,
    payment_key        text UNIQUE CHECK (length(payment_key) BETWEEN 1 AND 200),
    canceled_amount    bigint NOT NULL DEFAULT 0,
    approved_at        timestamptz,
    failure_code       text CHECK (length(failure_code) <= 100),
    failure_message    text CHECK (length(failure_message) <= 300),
    confirm_started_at timestamptz,
    version            integer NOT NULL DEFAULT 0,
    created_by         uuid NOT NULL REFERENCES app_users (id),
    request_id         text,
    created_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, invoice_id) REFERENCES invoices (tenant_id, id),
    CHECK (status IN ('READY', 'CONFIRMING', 'DONE', 'PARTIAL_CANCELED', 'CANCELED', 'FAILED', 'EXPIRED', 'REVIEW')),
    -- The status says how much has been returned, and the figures cannot say otherwise.
    CHECK (CASE WHEN status = 'PARTIAL_CANCELED' THEN canceled_amount > 0 AND canceled_amount < amount
                WHEN status = 'CANCELED' THEN canceled_amount = amount
                WHEN status = 'REVIEW' THEN canceled_amount BETWEEN 0 AND amount
                ELSE canceled_amount = 0 END),
    CHECK (status NOT IN ('CONFIRMING', 'DONE', 'PARTIAL_CANCELED', 'CANCELED') OR payment_key IS NOT NULL),
    CHECK (status NOT IN ('DONE', 'PARTIAL_CANCELED', 'CANCELED') OR approved_at IS NOT NULL)
);
CREATE INDEX payment_attempts_invoice_idx ON payment_attempts (tenant_id, invoice_id, created_at DESC);
CREATE INDEX payment_attempts_pending_idx ON payment_attempts (created_at) WHERE status IN ('READY', 'CONFIRMING');

-- ---------------------------------------------------------------------------------------------
-- A receipt has exactly one source
-- ---------------------------------------------------------------------------------------------
ALTER TABLE receipts
    ALTER COLUMN bank_event_id DROP NOT NULL,
    ALTER COLUMN bank_account_id DROP NOT NULL,
    ADD COLUMN payment_attempt_id uuid,
    ADD CONSTRAINT receipts_one_source_check CHECK (
        (bank_event_id IS NOT NULL AND bank_account_id IS NOT NULL AND payment_attempt_id IS NULL)
        OR (bank_event_id IS NULL AND bank_account_id IS NULL AND payment_attempt_id IS NOT NULL)),
    ADD CONSTRAINT receipts_payment_attempt_fkey
        FOREIGN KEY (tenant_id, payment_attempt_id) REFERENCES payment_attempts (tenant_id, id);
-- The last stop against booking one payment twice. A partial cancel reverses the receipt and
-- books the remainder as a new one, so only receipts that are still standing count.
CREATE UNIQUE INDEX receipts_live_payment_attempt_idx ON receipts (payment_attempt_id) WHERE reversed_at IS NULL;

-- Money the gateway returned to the payer. Append-only; one row per gateway cancel transaction.
CREATE TABLE payment_cancels (
    id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id              uuid NOT NULL REFERENCES tenants (id),
    attempt_id             uuid NOT NULL,
    transaction_key        text NOT NULL CHECK (length(transaction_key) BETWEEN 1 AND 64),
    amount                 bigint NOT NULL CHECK (amount > 0),
    reason                 text CHECK (length(reason) <= 200),
    canceled_at            timestamptz NOT NULL,
    reversed_receipt_id    uuid NOT NULL,
    -- The receipt for what is left of the payment; NULL when nothing is left.
    replacement_receipt_id uuid,
    created_by             uuid NOT NULL REFERENCES app_users (id),
    request_id             text,
    created_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, transaction_key),
    FOREIGN KEY (tenant_id, attempt_id) REFERENCES payment_attempts (tenant_id, id),
    FOREIGN KEY (tenant_id, reversed_receipt_id) REFERENCES receipts (tenant_id, id),
    FOREIGN KEY (tenant_id, replacement_receipt_id) REFERENCES receipts (tenant_id, id)
);
CREATE INDEX payment_cancels_attempt_idx ON payment_cancels (tenant_id, attempt_id, created_at);

-- ---------------------------------------------------------------------------------------------
-- The inbox, for a source that names an order instead of an account
-- ---------------------------------------------------------------------------------------------
-- Whose payment is this? The gateway's webhook has no session and its body is not trusted, so
-- the tenant comes from the attempt we stored ourselves when the payment was started.
CREATE FUNCTION payment_attempt_owner(p_order_id text)
    RETURNS TABLE (tenant_id uuid, attempt_id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$ SELECT a.tenant_id, a.id FROM payment_attempts a WHERE a.order_id = p_order_id $$;

-- Stores a gateway notification. Unlike a bank notification its content is only a hint to go
-- and ask the gateway, so two deliveries with the same key are the same event whatever their
-- bodies say: STORED, DUPLICATE, or QUARANTINED when the order is nobody's.
CREATE FUNCTION payment_event_store(p_source text, p_event_id text, p_payload text, p_payload_hash text, p_order_id text)
    RETURNS text
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    v_tenant uuid;
    v_id     bigint;
BEGIN
    SELECT o.tenant_id INTO v_tenant FROM payment_attempt_owner(p_order_id) o;
    INSERT INTO bank_events (source, event_id, payload, payload_hash, signature_valid, tenant_id, status, last_error)
    VALUES (p_source, p_event_id, p_payload, p_payload_hash, true, v_tenant,
            CASE WHEN v_tenant IS NULL THEN 'QUARANTINED' ELSE 'RECEIVED' END,
            CASE WHEN v_tenant IS NULL THEN 'UNKNOWN_ORDER' END)
    ON CONFLICT (source, event_id) DO NOTHING
    RETURNING id INTO v_id;
    IF v_id IS NULL THEN
        RETURN 'DUPLICATE';
    END IF;
    RETURN CASE WHEN v_tenant IS NULL THEN 'QUARANTINED' ELSE 'STORED' END;
END $$;

-- The worker now serves more than one source and has to know which one an event came from.
DROP FUNCTION bank_events_claim(text, integer, integer, integer);
CREATE FUNCTION bank_events_claim(p_owner text, p_lease_seconds integer, p_max_attempts integer, p_limit integer)
    RETURNS TABLE (id bigint, tenant_id uuid, source text, payload text, attempts integer)
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    UPDATE bank_events e
    SET status = 'FAILED', lease_owner = NULL, lease_expires_at = NULL,
        last_error = coalesce(e.last_error || '; ', '') || 'lease expired on the last attempt'
    WHERE e.id IN (SELECT q.id FROM bank_events q
                   WHERE q.status = 'PROCESSING' AND q.lease_expires_at < now() AND q.attempts >= p_max_attempts
                   FOR UPDATE SKIP LOCKED);
    RETURN QUERY
    UPDATE bank_events e
    SET status = 'PROCESSING', lease_owner = p_owner,
        lease_expires_at = now() + make_interval(secs => p_lease_seconds), attempts = e.attempts + 1
    WHERE e.id IN (SELECT q.id FROM bank_events q
                   WHERE (q.status = 'RECEIVED' AND q.next_attempt_at <= now())
                      OR (q.status = 'PROCESSING' AND q.lease_expires_at < now())
                   ORDER BY q.id LIMIT p_limit FOR UPDATE SKIP LOCKED)
    RETURNING e.id, e.tenant_id, e.source, e.payload, e.attempts;
END $$;

-- Attempts whose outcome nobody recorded: confirmations that were started and never finished
-- (the server died between the gateway's answer and our commit, or the gateway did not answer),
-- and attempts nobody came back to. The recovery job starts without a tenant scope.
CREATE FUNCTION payment_attempts_pending(p_confirm_age_seconds integer, p_ready_age_seconds integer, p_limit integer)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$ SELECT a.tenant_id, a.id FROM payment_attempts a
      WHERE (a.status = 'CONFIRMING' AND a.confirm_started_at < now() - make_interval(secs => p_confirm_age_seconds))
         OR (a.status = 'READY' AND a.created_at < now() - make_interval(secs => p_ready_age_seconds))
      ORDER BY a.created_at LIMIT p_limit $$;

REVOKE ALL ON FUNCTION payment_attempt_owner(text), payment_event_store(text, text, text, text, text),
    bank_events_claim(text, integer, integer, integer), payment_attempts_pending(integer, integer, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION payment_attempt_owner(text), payment_event_store(text, text, text, text, text),
    bank_events_claim(text, integer, integer, integer), payment_attempts_pending(integer, integer, integer) TO ${appRole};

-- ---------------------------------------------------------------------------------------------
-- Row-level security and grants
-- ---------------------------------------------------------------------------------------------
ALTER TABLE payment_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE payment_cancels ENABLE ROW LEVEL SECURITY;

CREATE POLICY payment_attempts_select ON payment_attempts FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY payment_attempts_insert ON payment_attempts FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY payment_attempts_update ON payment_attempts FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY payment_cancels_select ON payment_cancels FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY payment_cancels_insert ON payment_cancels FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());

GRANT SELECT, INSERT ON payment_attempts, payment_cancels TO ${appRole};
-- What an attempt is for (invoice, order id, amount, currency) is fixed when it is created;
-- only its progress changes. Cancels are written once.
GRANT UPDATE (status, payment_key, canceled_amount, approved_at, failure_code, failure_message, confirm_started_at,
    version, updated_at) ON payment_attempts TO ${appRole};
