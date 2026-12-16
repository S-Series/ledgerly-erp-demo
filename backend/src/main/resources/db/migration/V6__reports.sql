-- Phase 6: what the reports need that the documents did not carry yet.

-- Payment terms. An invoice is due this many days after its date; the due date is fixed on the
-- invoice when it is posted, so changing a customer's terms later does not move old invoices.
ALTER TABLE customers
    ADD COLUMN payment_terms_days integer NOT NULL DEFAULT 30 CHECK (payment_terms_days BETWEEN 0 AND 365);

ALTER TABLE invoices ADD COLUMN due_date date;
-- Invoices posted before this migration get the default terms.
UPDATE invoices SET due_date = invoice_date + 30;
ALTER TABLE invoices
    ALTER COLUMN due_date SET NOT NULL,
    ADD CONSTRAINT invoices_due_date_check CHECK (due_date >= invoice_date);

-- A standard cost per unit, for the stock valuation report only. Nothing posts cost of goods
-- sold and there is no inventory account in the ledger; zero means "no cost known".
ALTER TABLE items
    ADD COLUMN standard_cost bigint NOT NULL DEFAULT 0 CHECK (standard_cost >= 0);

-- Marks the tenants that exist to be shown. The mock data generator and the scripted demo
-- scenarios refuse every other tenant. Set by the demo seed, never through the API.
ALTER TABLE tenants ADD COLUMN demo boolean NOT NULL DEFAULT false;