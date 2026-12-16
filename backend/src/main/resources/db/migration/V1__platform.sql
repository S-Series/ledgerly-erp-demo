-- Platform foundation: tenants, users, memberships, audit log, sessions.
--
-- Tenant isolation is enforced in the database, not only in application code.
-- Every request-serving transaction sets app.tenant_id and app.user_id with SET LOCAL
-- semantics; the policies below read them. With neither set, every policy evaluates
-- to NULL and the query sees no rows (fail closed).
--
-- RLS is enabled but not forced: the schema owner (migrations, the login lookup
-- function) bypasses it; the app role ${appRole} never does.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE FUNCTION app_tenant_id() RETURNS uuid LANGUAGE sql STABLE
AS $$ SELECT nullif(current_setting('app.tenant_id', true), '')::uuid $$;

CREATE FUNCTION app_user_id() RETURNS uuid LANGUAGE sql STABLE
AS $$ SELECT nullif(current_setting('app.user_id', true), '')::uuid $$;

CREATE TABLE tenants (
    id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug                 text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{2,40}$'),
    name                 text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    plan                 text NOT NULL DEFAULT 'STARTER' CHECK (plan IN ('STARTER', 'GROWTH')),
    currency             char(3) NOT NULL DEFAULT 'KRW',
    -- Basis points: 1000 = 10.00%. Money and rates are integers, never floats.
    tax_rate_bps         integer NOT NULL DEFAULT 1000 CHECK (tax_rate_bps BETWEEN 0 AND 10000),
    -- Orders above this amount (minor currency units) need a second person's approval.
    order_approval_limit bigint NOT NULL DEFAULT 5000000 CHECK (order_approval_limit >= 0),
    document_prefix      text NOT NULL DEFAULT '' CHECK (document_prefix ~ '^[A-Z0-9]{0,6}$'),
    version              integer NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE app_users (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    email         text NOT NULL CHECK (email = lower(email)),
    display_name  text NOT NULL,
    password_hash text NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    UNIQUE (email)
);

CREATE TABLE memberships (
    tenant_id  uuid NOT NULL REFERENCES tenants (id),
    user_id    uuid NOT NULL REFERENCES app_users (id),
    role       text NOT NULL CHECK (role IN ('ADMIN', 'SALES', 'WAREHOUSE', 'ACCOUNTING')),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, user_id)
);
CREATE INDEX memberships_user_idx ON memberships (user_id);

-- Append-only: the app role gets INSERT and SELECT, never UPDATE or DELETE.
CREATE TABLE audit_log (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id     uuid NOT NULL REFERENCES tenants (id),
    actor_user_id uuid NOT NULL REFERENCES app_users (id),
    action        text NOT NULL,
    target_type   text NOT NULL,
    target_id     text NOT NULL,
    before_state  jsonb,
    after_state   jsonb,
    request_id    text,
    created_at    timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX audit_log_tenant_idx ON audit_log (tenant_id, id DESC);

ALTER TABLE tenants ENABLE ROW LEVEL SECURITY;
ALTER TABLE app_users ENABLE ROW LEVEL SECURITY;
ALTER TABLE memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_log ENABLE ROW LEVEL SECURITY;

-- A user may always see their own memberships (needed to pick a tenant at login).
CREATE POLICY memberships_select ON memberships FOR SELECT
    USING (tenant_id = app_tenant_id() OR user_id = app_user_id());
CREATE POLICY memberships_update ON memberships FOR UPDATE
    USING (tenant_id = app_tenant_id()) WITH CHECK (tenant_id = app_tenant_id());

CREATE POLICY tenants_select ON tenants FOR SELECT
    USING (id = app_tenant_id()
        OR EXISTS (SELECT 1 FROM memberships m WHERE m.tenant_id = tenants.id AND m.user_id = app_user_id()));
CREATE POLICY tenants_update ON tenants FOR UPDATE
    USING (id = app_tenant_id()) WITH CHECK (id = app_tenant_id());

CREATE POLICY app_users_select ON app_users FOR SELECT
    USING (id = app_user_id()
        OR EXISTS (SELECT 1 FROM memberships m WHERE m.user_id = app_users.id AND m.tenant_id = app_tenant_id()));

CREATE POLICY audit_log_select ON audit_log FOR SELECT USING (tenant_id = app_tenant_id());
CREATE POLICY audit_log_insert ON audit_log FOR INSERT
    WITH CHECK (tenant_id = app_tenant_id() AND actor_user_id = app_user_id());

GRANT SELECT ON tenants, app_users, memberships, audit_log TO ${appRole};
GRANT UPDATE (name, tax_rate_bps, order_approval_limit, document_prefix, version, updated_at) ON tenants TO ${appRole};
GRANT UPDATE (role) ON memberships TO ${appRole};
GRANT INSERT ON audit_log TO ${appRole};

-- Login has to find a user before any tenant or user context exists. This is the
-- single, narrow path around RLS: one row by exact email, nothing else.
CREATE FUNCTION auth_find_user(p_email text)
    RETURNS TABLE (id uuid, password_hash text)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$ SELECT u.id, u.password_hash FROM app_users u WHERE u.email = lower(p_email) $$;
REVOKE ALL ON FUNCTION auth_find_user(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION auth_find_user(text) TO ${appRole};

-- Spring Session JDBC tables (HTTP sessions survive a server restart).
CREATE TABLE spring_session (
    primary_id            char(36) NOT NULL,
    session_id            char(36) NOT NULL,
    creation_time         bigint NOT NULL,
    last_access_time      bigint NOT NULL,
    max_inactive_interval int NOT NULL,
    expiry_time           bigint NOT NULL,
    principal_name        varchar(100),
    CONSTRAINT spring_session_pk PRIMARY KEY (primary_id)
);
CREATE UNIQUE INDEX spring_session_ix1 ON spring_session (session_id);
CREATE INDEX spring_session_ix2 ON spring_session (expiry_time);
CREATE INDEX spring_session_ix3 ON spring_session (principal_name);

CREATE TABLE spring_session_attributes (
    session_primary_id char(36) NOT NULL,
    attribute_name     varchar(200) NOT NULL,
    attribute_bytes    bytea NOT NULL,
    CONSTRAINT spring_session_attributes_pk PRIMARY KEY (session_primary_id, attribute_name),
    CONSTRAINT spring_session_attributes_fk FOREIGN KEY (session_primary_id)
        REFERENCES spring_session (primary_id) ON DELETE CASCADE
);
GRANT SELECT, INSERT, UPDATE, DELETE ON spring_session, spring_session_attributes TO ${appRole};
