-- Invoices, the general ledger, customer payments and the bank notification inbox.
--
-- Three rules are held by the database itself, whatever the application does:
--   1. A journal entry balances (and has at least two lines) or its transaction does not commit.
--   2. Nothing is posted into a closed period.
--   3. Posted documents and ledger rows are never changed: the app role can INSERT and SELECT
--      them, and UPDATE nothing but a few progress counters named in the grants below.

-- ---------------------------------------------------------------------------------------------
-- The system actor
-- ---------------------------------------------------------------------------------------------
-- Work that no person started (a bank notification being booked) is recorded under this user.
-- It is an ordinary row, so every "who did this" column keeps its foreign key and audit rows
-- need no special case. It has no membership and a password hash that matches nothing, so
-- nobody can sign in as it, and no policy shows the row to any tenant: the application knows
-- the id and names it itself wherever it lists who wrote a row.
INSERT INTO app_users (id, email, display_name, password_hash)
VALUES ('00000000-0000-4000-8000-000000000001', 'system@ledgerly.internal', '시스템', '!');

-- ---------------------------------------------------------------------------------------------
-- Additions to phase 3 tables
-- ---------------------------------------------------------------------------------------------
ALTER TABLE document_sequences DROP CONSTRAINT document_sequences_doc_type_check;
ALTER TABLE document_sequences ADD CONSTRAINT document_sequences_doc_type_check
    CHECK (doc_type IN ('SO', 'SH', 'RT', 'IV', 'CN', 'RC'));

-- invoiced_qty: units of this line on invoices that are not void.
-- credited_qty: returned units that had been invoiced and were therefore credited.
-- Returned units that were never invoiced are simply not invoiced; what can still be invoiced
-- is shipped_qty - invoiced_qty - (returned_qty - credited_qty).
ALTER TABLE sales_order_lines
    ADD COLUMN invoiced_qty bigint NOT NULL DEFAULT 0 CHECK (invoiced_qty >= 0),
    ADD COLUMN credited_qty bigint NOT NULL DEFAULT 0 CHECK (credited_qty >= 0),
    ADD CHECK (invoiced_qty <= shipped_qty),
    ADD CHECK (credited_qty <= returned_qty),
    ADD CHECK (credited_qty <= invoiced_qty),
    ADD CHECK (invoiced_qty + returned_qty - credited_qty <= shipped_qty);
GRANT UPDATE (invoiced_qty, credited_qty) ON sales_order_lines TO ${appRole};

-- ---------------------------------------------------------------------------------------------
-- Chart of accounts and periods
-- ---------------------------------------------------------------------------------------------
-- A small, fixed chart. The application posts to these six codes; tenants cannot edit them.
CREATE TABLE accounts (
    tenant_id   uuid NOT NULL REFERENCES tenants (id),
    code        text NOT NULL CHECK (code ~ '^[0-9]{4}$'),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    type        text NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE')),
    -- The side on which the account normally carries its balance.
    normal_side text NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    PRIMARY KEY (tenant_id, code)
);

-- A month without a row is open. Closing writes the row; reopening is not built, so the app
-- role can only insert CLOSED rows.
CREATE TABLE fiscal_periods (
    tenant_id uuid NOT NULL REFERENCES tenants (id),
    year      integer NOT NULL CHECK (year BETWEEN 1900 AND 9999),
    month     integer NOT NULL CHECK (month BETWEEN 1 AND 12),
    status    text NOT NULL CHECK (status IN ('OPEN', 'CLOSED')),
    closed_by uuid REFERENCES app_users (id),
    closed_at timestamptz,
    reason    text CHECK (length(reason) BETWEEN 1 AND 200),
    PRIMARY KEY (tenant_id, year, month),
    CHECK ((status = 'CLOSED') = (closed_by IS NOT NULL AND closed_at IS NOT NULL AND reason IS NOT NULL))
);

-- Posting into a period and closing it exclude each other through this lock: a posting holds
-- it shared until its transaction ends, a close takes it exclusively. So a close waits for
-- postings that are under way, and a posting that starts later sees the period closed.
CREATE FUNCTION ledger_period_lock_key(p_tenant uuid, p_year integer, p_month integer) RETURNS bigint
    LANGUAGE sql IMMUTABLE
AS $$ SELECT hashtextextended('period:' || p_tenant || ':' || p_year || '-' || p_month, 0) $$;

CREATE FUNCTION fiscal_period_lock() RETURNS trigger LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(ledger_period_lock_key(NEW.tenant_id, NEW.year, NEW.month));
    -- Stamped only now, with the lock held: every entry of the period was written before this moment.
    IF NEW.status = 'CLOSED' THEN
        NEW.closed_at := clock_timestamp();
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER fiscal_periods_lock BEFORE INSERT OR UPDATE ON fiscal_periods
    FOR EACH ROW EXECUTE FUNCTION fiscal_period_lock();

-- ---------------------------------------------------------------------------------------------
-- Journal: double entry, append-only
-- ---------------------------------------------------------------------------------------------
CREATE TABLE journal_entries (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id         uuid NOT NULL REFERENCES tenants (id),
    -- The business date; it decides the period.
    entry_date        date NOT NULL,
    description       text NOT NULL CHECK (length(description) BETWEEN 1 AND 200),
    -- The document that caused the entry, by type and number.
    -- Everything a receipt does (booking, applying, releasing, reversing) is filed under the receipt.
    source_type       text NOT NULL CHECK (source_type IN ('INVOICE', 'CREDIT_NOTE', 'RECEIPT')),
    source_id         text NOT NULL CHECK (length(source_id) BETWEEN 1 AND 80),
    -- Set on an entry that takes another entry back. An entry can be reversed once.
    reverses_entry_id bigint,
    created_by        uuid NOT NULL REFERENCES app_users (id),
    request_id        text,
    created_at        timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, reverses_entry_id),
    CHECK (reverses_entry_id <> id),
    FOREIGN KEY (tenant_id, reverses_entry_id) REFERENCES journal_entries (tenant_id, id)
);
CREATE INDEX journal_entries_date_idx ON journal_entries (tenant_id, entry_date);
CREATE INDEX journal_entries_source_idx ON journal_entries (tenant_id, source_type, source_id);

CREATE TABLE journal_lines (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    uuid NOT NULL REFERENCES tenants (id),
    entry_id     bigint NOT NULL,
    line_no      integer NOT NULL CHECK (line_no > 0),
    account_code text NOT NULL,
    -- Minor currency units. Exactly one side is positive.
    debit        bigint NOT NULL DEFAULT 0,
    credit       bigint NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, entry_id, line_no),
    CHECK ((debit > 0 AND credit = 0) OR (debit = 0 AND credit > 0)),
    FOREIGN KEY (tenant_id, entry_id) REFERENCES journal_entries (tenant_id, id),
    FOREIGN KEY (tenant_id, account_code) REFERENCES accounts (tenant_id, code)
);
CREATE INDEX journal_lines_account_idx ON journal_lines (tenant_id, account_code);

-- Refuses an entry dated in a closed period, at once. Runs as the owner so that the check
-- does not depend on what the caller's row-level scope lets it see.
CREATE FUNCTION journal_entry_period_guard() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    v_year  integer := extract(year FROM NEW.entry_date);
    v_month integer := extract(month FROM NEW.entry_date);
BEGIN
    PERFORM pg_advisory_xact_lock_shared(ledger_period_lock_key(NEW.tenant_id, v_year, v_month));
    IF EXISTS (SELECT 1 FROM fiscal_periods p
               WHERE p.tenant_id = NEW.tenant_id AND p.year = v_year AND p.month = v_month AND p.status = 'CLOSED') THEN
        RAISE EXCEPTION 'PERIOD_CLOSED: % is in a closed period', NEW.entry_date USING ERRCODE = 'LG001';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER journal_entries_period_guard BEFORE INSERT ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION journal_entry_period_guard();

-- Runs when the transaction commits, for every entry and every line written in it: the entry
-- must have at least two lines, equal debits and credits, and must not sit in a closed period
-- (the last also covers a line added to an older entry).
CREATE FUNCTION journal_entry_check() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    v_entry  bigint := (to_jsonb(NEW) ->> TG_ARGV[0])::bigint;
    v_tenant uuid;
    v_date   date;
    v_lines  bigint;
    v_debit  numeric;
    v_credit numeric;
BEGIN
    SELECT e.tenant_id, e.entry_date INTO v_tenant, v_date FROM journal_entries e WHERE e.id = v_entry;
    PERFORM pg_advisory_xact_lock_shared(
        ledger_period_lock_key(v_tenant, extract(year FROM v_date)::integer, extract(month FROM v_date)::integer));
    IF EXISTS (SELECT 1 FROM fiscal_periods p
               WHERE p.tenant_id = v_tenant AND p.year = extract(year FROM v_date)
                 AND p.month = extract(month FROM v_date) AND p.status = 'CLOSED') THEN
        RAISE EXCEPTION 'PERIOD_CLOSED: % is in a closed period', v_date USING ERRCODE = 'LG001';
    END IF;
    SELECT count(*), coalesce(sum(l.debit), 0), coalesce(sum(l.credit), 0) INTO v_lines, v_debit, v_credit
    FROM journal_lines l WHERE l.entry_id = v_entry;
    IF v_lines < 2 OR v_debit <> v_credit THEN
        RAISE EXCEPTION 'UNBALANCED_ENTRY: entry % has % lines, debit %, credit %', v_entry, v_lines, v_debit, v_credit
            USING ERRCODE = 'LG002';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER journal_entries_balanced AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION journal_entry_check('id');
CREATE CONSTRAINT TRIGGER journal_lines_balanced AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION journal_entry_check('entry_id');

-- ---------------------------------------------------------------------------------------------
-- Invoices and credit notes
-- ---------------------------------------------------------------------------------------------
-- An invoice's amounts never change. What changes is how much of it has been paid and how
-- much has been credited, and the status is a function of those two figures.
CREATE TABLE invoices (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    invoice_no      text NOT NULL CHECK (length(invoice_no) BETWEEN 1 AND 40),
    order_id        uuid NOT NULL,
    customer_id     uuid NOT NULL,
    invoice_date    date NOT NULL,
    currency        char(3) NOT NULL,
    subtotal        bigint NOT NULL CHECK (subtotal > 0),
    tax             bigint NOT NULL CHECK (tax >= 0),
    total           bigint NOT NULL,
    paid_amount     bigint NOT NULL DEFAULT 0 CHECK (paid_amount >= 0),
    credited_amount bigint NOT NULL DEFAULT 0 CHECK (credited_amount >= 0),
    status          text NOT NULL DEFAULT 'OPEN',
    idempotency_key uuid NOT NULL,
    request_hash    text NOT NULL,
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, invoice_no),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, id),
    CHECK (total = subtotal + tax),
    CHECK (paid_amount + credited_amount <= total),
    CHECK (status = CASE WHEN credited_amount = total THEN 'VOID'
                         WHEN paid_amount + credited_amount = total THEN 'PAID'
                         WHEN paid_amount + credited_amount > 0 THEN 'PARTIALLY_PAID'
                         ELSE 'OPEN' END),
    FOREIGN KEY (tenant_id, order_id) REFERENCES sales_orders (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customers (tenant_id, id)
);
CREATE INDEX invoices_list_idx ON invoices (tenant_id, created_at DESC, id DESC);
CREATE INDEX invoices_order_idx ON invoices (tenant_id, order_id);
CREATE INDEX invoices_customer_idx ON invoices (tenant_id, customer_id);

CREATE TABLE invoice_lines (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     uuid NOT NULL REFERENCES tenants (id),
    invoice_id    uuid NOT NULL,
    order_id      uuid NOT NULL,
    order_line_id uuid NOT NULL,
    quantity      bigint NOT NULL CHECK (quantity > 0),
    unit_price    bigint NOT NULL CHECK (unit_price >= 0),
    line_total    bigint NOT NULL,
    credited_qty  bigint NOT NULL DEFAULT 0 CHECK (credited_qty >= 0),
    UNIQUE (tenant_id, invoice_id, order_line_id),
    UNIQUE (tenant_id, invoice_id, id),
    CHECK (line_total = unit_price * quantity),
    CHECK (credited_qty <= quantity),
    FOREIGN KEY (tenant_id, invoice_id) REFERENCES invoices (tenant_id, id),
    FOREIGN KEY (tenant_id, order_id, order_line_id) REFERENCES sales_order_lines (tenant_id, order_id, id)
);
CREATE INDEX invoice_lines_order_line_idx ON invoice_lines (tenant_id, order_line_id);

ALTER TABLE sales_returns ADD CONSTRAINT sales_returns_tenant_id_key UNIQUE (tenant_id, id);

-- A credit note takes back part or all of one invoice: because goods came back (RETURN) or
-- because the invoice should not have existed (VOID, always the whole remainder).
CREATE TABLE credit_notes (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    credit_no       text NOT NULL CHECK (length(credit_no) BETWEEN 1 AND 40),
    invoice_id      uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('RETURN', 'VOID')),
    sales_return_id uuid,
    reason          text NOT NULL CHECK (length(reason) BETWEEN 1 AND 200),
    credit_date     date NOT NULL,
    subtotal        bigint NOT NULL CHECK (subtotal >= 0),
    tax             bigint NOT NULL CHECK (tax >= 0),
    total           bigint NOT NULL CHECK (total > 0),
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, credit_no),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, invoice_id, sales_return_id),
    CHECK (total = subtotal + tax),
    CHECK ((kind = 'RETURN') = (sales_return_id IS NOT NULL)),
    FOREIGN KEY (tenant_id, invoice_id) REFERENCES invoices (tenant_id, id),
    FOREIGN KEY (tenant_id, sales_return_id) REFERENCES sales_returns (tenant_id, id)
);
CREATE UNIQUE INDEX credit_notes_one_void_idx ON credit_notes (tenant_id, invoice_id) WHERE kind = 'VOID';
CREATE INDEX credit_notes_invoice_idx ON credit_notes (tenant_id, invoice_id);

CREATE TABLE credit_note_lines (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    credit_note_id  uuid NOT NULL,
    invoice_id      uuid NOT NULL,
    invoice_line_id uuid NOT NULL,
    quantity        bigint NOT NULL CHECK (quantity > 0),
    amount          bigint NOT NULL CHECK (amount >= 0),
    UNIQUE (tenant_id, credit_note_id, invoice_line_id),
    FOREIGN KEY (tenant_id, credit_note_id) REFERENCES credit_notes (tenant_id, id),
    FOREIGN KEY (tenant_id, invoice_id, invoice_line_id) REFERENCES invoice_lines (tenant_id, invoice_id, id)
);

-- ---------------------------------------------------------------------------------------------
-- Bank accounts and the notification inbox
-- ---------------------------------------------------------------------------------------------
-- An account number belongs to one tenant in the whole system: it is how a notification that
-- names no tenant finds its owner.
CREATE TABLE bank_accounts (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants (id),
    account_no text NOT NULL UNIQUE CHECK (account_no ~ '^[0-9-]{6,30}$'),
    bank_name  text NOT NULL CHECK (length(bank_name) BETWEEN 1 AND 60),
    UNIQUE (tenant_id, id)
);

-- Every notification that passed the signature check, exactly as it arrived. It is stored
-- before anything is done with it and processed afterwards by a worker.
--   RECEIVED     waiting for a worker (again after a failed attempt, from next_attempt_at)
--   PROCESSING   claimed by lease_owner until lease_expires_at
--   PROCESSED    booked as a receipt
--   FAILED       gave up after the allowed number of attempts
--   QUARANTINED  cannot be handled without a person: unknown account, unusable content, or the
--                same event id arrived again with different content
CREATE TABLE bank_events (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    source           text NOT NULL CHECK (length(source) BETWEEN 1 AND 40),
    event_id         text NOT NULL CHECK (length(event_id) BETWEEN 1 AND 100),
    payload          text NOT NULL,
    payload_hash     text NOT NULL,
    -- Unsigned or wrongly signed notifications are rejected and never stored.
    signature_valid  boolean NOT NULL CHECK (signature_valid),
    account_no       text,
    -- NULL when the account number is nobody's.
    tenant_id        uuid REFERENCES tenants (id),
    status           text NOT NULL CHECK (status IN ('RECEIVED', 'PROCESSING', 'PROCESSED', 'FAILED', 'QUARANTINED')),
    attempts         integer NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL DEFAULT now(),
    lease_owner      text,
    lease_expires_at timestamptz,
    last_error       text,
    -- The first differing content that arrived under this event id, kept as evidence.
    conflict_payload text,
    conflict_at      timestamptz,
    received_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    processed_at     timestamptz,
    UNIQUE (source, event_id),
    UNIQUE (tenant_id, id),
    CHECK ((status = 'PROCESSING') = (lease_owner IS NOT NULL AND lease_expires_at IS NOT NULL))
);
CREATE INDEX bank_events_queue_idx ON bank_events (id) WHERE status IN ('RECEIVED', 'PROCESSING');
CREATE INDEX bank_events_tenant_idx ON bank_events (tenant_id, id DESC);

-- ---------------------------------------------------------------------------------------------
-- Receipts and their application to invoices
-- ---------------------------------------------------------------------------------------------
-- One deposit is one receipt. applied_amount is what currently sits on invoices; the rest is
-- the customer's unapplied money. customer_id is unknown until the receipt is first matched.
CREATE TABLE receipts (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    receipt_no      text NOT NULL CHECK (length(receipt_no) BETWEEN 1 AND 40),
    bank_event_id   bigint NOT NULL,
    bank_account_id uuid NOT NULL,
    customer_id     uuid,
    receipt_date    date NOT NULL,
    -- The date the bank says the money arrived; it may lie in an earlier, closed period.
    value_date      date NOT NULL,
    amount          bigint NOT NULL CHECK (amount > 0),
    applied_amount  bigint NOT NULL DEFAULT 0 CHECK (applied_amount >= 0),
    status          text NOT NULL,
    payer_name      text CHECK (length(payer_name) <= 100),
    memo            text CHECK (length(memo) <= 200),
    reversed_by     uuid REFERENCES app_users (id),
    reversed_at     timestamptz,
    reversal_reason text CHECK (length(reversal_reason) BETWEEN 1 AND 200),
    version         integer NOT NULL DEFAULT 0,
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, receipt_no),
    UNIQUE (tenant_id, id),
    -- The last stop against booking one notification twice.
    UNIQUE (bank_event_id),
    CHECK (applied_amount <= amount),
    CHECK ((reversed_at IS NULL) = (reversed_by IS NULL) AND (reversed_at IS NULL) = (reversal_reason IS NULL)),
    CHECK (status = CASE WHEN reversed_at IS NOT NULL THEN 'REVERSED'
                         WHEN applied_amount = amount THEN 'APPLIED'
                         WHEN applied_amount > 0 THEN 'PARTIALLY_APPLIED'
                         ELSE 'UNMATCHED' END),
    CHECK (reversed_at IS NULL OR applied_amount = 0),
    FOREIGN KEY (tenant_id, bank_event_id) REFERENCES bank_events (tenant_id, id),
    FOREIGN KEY (tenant_id, bank_account_id) REFERENCES bank_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customers (tenant_id, id)
);
CREATE INDEX receipts_list_idx ON receipts (tenant_id, created_at DESC, id DESC);

-- Append-only. A positive amount puts money of the receipt on the invoice; a negative amount
-- takes it off again (the invoice was credited or voided, or the receipt was reversed).
CREATE TABLE receipt_applications (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenants (id),
    receipt_id      uuid NOT NULL,
    invoice_id      uuid NOT NULL,
    amount          bigint NOT NULL CHECK (amount <> 0),
    reason          text NOT NULL CHECK (reason IN ('AUTO_MATCH', 'MANUAL', 'INVOICE_CREDITED', 'RECEIPT_REVERSED')),
    idempotency_key uuid,
    request_hash    text,
    created_by      uuid NOT NULL REFERENCES app_users (id),
    request_id      text,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, receipt_id) REFERENCES receipts (tenant_id, id),
    FOREIGN KEY (tenant_id, invoice_id) REFERENCES invoices (tenant_id, id)
);
CREATE INDEX receipt_applications_receipt_idx ON receipt_applications (tenant_id, receipt_id, created_at);
CREATE INDEX receipt_applications_invoice_idx ON receipt_applications (tenant_id, invoice_id, created_at);

-- ---------------------------------------------------------------------------------------------
-- The inbox is written only through these functions
-- ---------------------------------------------------------------------------------------------
-- A notification names an account, not a tenant, and the worker that books it starts without
-- any tenant scope. Instead of opening the table to an unscoped app role, each step is one
-- narrow function that runs as the owner.

-- Whose account is this? The one lookup that crosses tenants.
CREATE FUNCTION bank_account_owner(p_account_no text)
    RETURNS TABLE (tenant_id uuid, bank_account_id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$ SELECT a.tenant_id, a.id FROM bank_accounts a WHERE a.account_no = p_account_no $$;

-- Stores a verified notification. Returns STORED, QUARANTINED (unknown account), DUPLICATE
-- (same id, same content: nothing to do) or CONFLICT (same id, different content: the stored
-- event is quarantined unless it has already been booked, and the new content is kept).
CREATE FUNCTION bank_event_store(p_source text, p_event_id text, p_payload text, p_payload_hash text, p_account_no text)
    RETURNS text
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    v_tenant uuid;
    v_id     bigint;
    v_hash   text;
BEGIN
    SELECT o.tenant_id INTO v_tenant FROM bank_account_owner(p_account_no) o;
    INSERT INTO bank_events (source, event_id, payload, payload_hash, signature_valid, account_no, tenant_id, status, last_error)
    VALUES (p_source, p_event_id, p_payload, p_payload_hash, true, p_account_no, v_tenant,
            CASE WHEN v_tenant IS NULL THEN 'QUARANTINED' ELSE 'RECEIVED' END,
            CASE WHEN v_tenant IS NULL THEN 'UNKNOWN_ACCOUNT' END)
    ON CONFLICT (source, event_id) DO NOTHING
    RETURNING id INTO v_id;
    IF v_id IS NOT NULL THEN
        RETURN CASE WHEN v_tenant IS NULL THEN 'QUARANTINED' ELSE 'STORED' END;
    END IF;

    -- An exact repeat is answered without waiting for a worker that may be booking the event.
    SELECT e.id, e.payload_hash INTO v_id, v_hash FROM bank_events e
    WHERE e.source = p_source AND e.event_id = p_event_id;
    IF v_hash = p_payload_hash THEN
        RETURN 'DUPLICATE';
    END IF;
    UPDATE bank_events e
    SET conflict_payload = coalesce(e.conflict_payload, p_payload),
        conflict_at = coalesce(e.conflict_at, now()),
        status = CASE WHEN e.status = 'PROCESSED' THEN e.status ELSE 'QUARANTINED' END,
        last_error = CASE WHEN e.status = 'PROCESSED' THEN e.last_error ELSE 'CONFLICTING_DUPLICATE' END,
        lease_owner = CASE WHEN e.status = 'PROCESSED' THEN e.lease_owner END,
        lease_expires_at = CASE WHEN e.status = 'PROCESSED' THEN e.lease_expires_at END
    WHERE e.id = v_id;
    RETURN 'CONFLICT';
END $$;

-- Hands up to p_limit waiting events to one worker, skipping rows another worker is taking
-- right now. An event whose worker did not finish within its lease is handed out again, until
-- it has been tried p_max_attempts times.
CREATE FUNCTION bank_events_claim(p_owner text, p_lease_seconds integer, p_max_attempts integer, p_limit integer)
    RETURNS TABLE (id bigint, tenant_id uuid, payload text, attempts integer)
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
    RETURNING e.id, e.tenant_id, e.payload, e.attempts;
END $$;

-- Marks an event booked. Called first in the transaction that books it, so the mark and the
-- receipt commit together. False means the caller no longer holds the event (its lease was
-- taken over, or the event was quarantined meanwhile) and must book nothing.
CREATE FUNCTION bank_event_finish(p_id bigint, p_owner text) RETURNS boolean
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    UPDATE bank_events e
    SET status = 'PROCESSED', processed_at = now(), lease_owner = NULL, lease_expires_at = NULL, last_error = NULL
    WHERE e.id = p_id AND e.status = 'PROCESSING' AND e.lease_owner = p_owner;
    RETURN FOUND;
END $$;

-- Gives an event back after an attempt that booked nothing: to be tried again after a delay
-- (RECEIVED), or set aside (FAILED, QUARANTINED). Only the current lease holder can do it.
CREATE FUNCTION bank_event_release(p_id bigint, p_owner text, p_status text, p_error text, p_delay_seconds integer)
    RETURNS boolean
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    IF p_status NOT IN ('RECEIVED', 'FAILED', 'QUARANTINED') THEN
        RAISE EXCEPTION 'An event cannot be released as %', p_status;
    END IF;
    UPDATE bank_events e
    SET status = p_status, last_error = left(p_error, 500), lease_owner = NULL, lease_expires_at = NULL,
        next_attempt_at = now() + make_interval(secs => p_delay_seconds)
    WHERE e.id = p_id AND e.status = 'PROCESSING' AND e.lease_owner = p_owner;
    RETURN FOUND;
END $$;

-- What became of a notification, for its sender.
CREATE FUNCTION bank_event_status(p_source text, p_event_id text)
    RETURNS TABLE (id bigint, status text, attempts integer, last_error text, conflicting boolean)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$ SELECT e.id, e.status, e.attempts, e.last_error, e.conflict_at IS NOT NULL
      FROM bank_events e WHERE e.source = p_source AND e.event_id = p_event_id $$;

REVOKE ALL ON FUNCTION bank_account_owner(text), bank_event_store(text, text, text, text, text),
    bank_events_claim(text, integer, integer, integer), bank_event_finish(bigint, text),
    bank_event_release(bigint, text, text, text, integer), bank_event_status(text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION bank_account_owner(text), bank_event_store(text, text, text, text, text),
    bank_events_claim(text, integer, integer, integer), bank_event_finish(bigint, text),
    bank_event_release(bigint, text, text, text, integer), bank_event_status(text, text) TO ${appRole};

-- ---------------------------------------------------------------------------------------------
-- Row-level security and grants
-- ---------------------------------------------------------------------------------------------
ALTER TABLE accounts ENABLE ROW LEVEL SECURITY;
ALTER TABLE fiscal_periods ENABLE ROW LEVEL SECURITY;
ALTER TABLE journal_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE journal_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE invoices ENABLE ROW LEVEL SECURITY;
ALTER TABLE invoice_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE credit_notes ENABLE ROW LEVEL SECURITY;
ALTER TABLE credit_note_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE bank_accounts ENABLE ROW LEVEL SECURITY;
ALTER TABLE bank_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE receipts ENABLE ROW LEVEL SECURITY;
ALTER TABLE receipt_applications ENABLE ROW LEVEL SECURITY;

CREATE POLICY accounts_select ON accounts FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY bank_accounts_select ON bank_accounts FOR SELECT USING (tenant_id = app_tenant_id());
-- A tenant sees the notifications addressed to its accounts. Nobody writes the table directly.
CREATE POLICY bank_events_select ON bank_events FOR SELECT USING (tenant_id = app_tenant_id());

CREATE POLICY fiscal_periods_select ON fiscal_periods FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY fiscal_periods_insert ON fiscal_periods FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND status = 'CLOSED' AND closed_by = app_user_id());

CREATE POLICY journal_entries_select ON journal_entries FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY journal_entries_insert ON journal_entries FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY journal_lines_select ON journal_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY journal_lines_insert ON journal_lines FOR INSERT WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY invoices_select ON invoices FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY invoices_insert ON invoices FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY invoices_update ON invoices FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY invoice_lines_select ON invoice_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY invoice_lines_insert ON invoice_lines FOR INSERT WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY invoice_lines_update ON invoice_lines FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY credit_notes_select ON credit_notes FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY credit_notes_insert ON credit_notes FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY credit_note_lines_select ON credit_note_lines FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY credit_note_lines_insert ON credit_note_lines FOR INSERT WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY receipts_select ON receipts FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY receipts_insert ON receipts FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());
CREATE POLICY receipts_update ON receipts FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());
CREATE POLICY receipt_applications_select ON receipt_applications FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY receipt_applications_insert ON receipt_applications FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND created_by = app_user_id());

GRANT SELECT ON accounts, fiscal_periods, journal_entries, journal_lines, invoices, invoice_lines, credit_notes,
    credit_note_lines, bank_accounts, bank_events, receipts, receipt_applications TO ${appRole};
-- Ledger rows and posted documents: written once.
GRANT INSERT ON fiscal_periods, journal_entries, journal_lines, invoices, invoice_lines, credit_notes,
    credit_note_lines, receipts, receipt_applications TO ${appRole};
-- The only things that change after posting: how much of an invoice is settled, and where a
-- receipt's money currently sits.
GRANT UPDATE (paid_amount, credited_amount, status) ON invoices TO ${appRole};
GRANT UPDATE (credited_qty) ON invoice_lines TO ${appRole};
GRANT UPDATE (applied_amount, status, customer_id, reversed_by, reversed_at, reversal_reason, version) ON receipts TO ${appRole};
