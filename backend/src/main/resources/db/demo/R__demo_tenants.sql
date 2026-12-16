-- Demo tenants and one account per role. All names are fictional.
-- Every demo account uses the password "demo1234"; this is a demo, not a secret.
-- Two tenants exist so that isolation can be shown, not just claimed.

INSERT INTO tenants (id, slug, name, plan, document_prefix, order_approval_limit) VALUES
    ('11111111-1111-4111-8111-111111111111', 'moa-trade', '모아유통', 'GROWTH', 'MOA', 5000000),
    ('22222222-2222-4222-8222-222222222222', 'nuri-supply', '누리상사', 'STARTER', 'NURI', 3000000)
ON CONFLICT (id) DO NOTHING;

WITH demo(tenant_id, local_part, domain, display_name, role) AS (VALUES
    ('11111111-1111-4111-8111-111111111111'::uuid, 'admin', 'moa.example', '모아 관리자', 'ADMIN'),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'sales', 'moa.example', '모아 영업', 'SALES'),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'warehouse', 'moa.example', '모아 창고', 'WAREHOUSE'),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'accounting', 'moa.example', '모아 회계', 'ACCOUNTING'),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'admin', 'nuri.example', '누리 관리자', 'ADMIN'),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'sales', 'nuri.example', '누리 영업', 'SALES'),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'warehouse', 'nuri.example', '누리 창고', 'WAREHOUSE'),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'accounting', 'nuri.example', '누리 회계', 'ACCOUNTING')
), inserted AS (
    INSERT INTO app_users (email, display_name, password_hash)
    SELECT local_part || '@' || domain, display_name, crypt('demo1234', gen_salt('bf', 10)) FROM demo
    ON CONFLICT (email) DO NOTHING
    RETURNING id, email
)
INSERT INTO memberships (tenant_id, user_id, role)
SELECT d.tenant_id, i.id, d.role FROM demo d JOIN inserted i ON i.email = d.local_part || '@' || d.domain
ON CONFLICT DO NOTHING;

-- Only these two may receive generated mock data and run the scripted demo scenarios.
UPDATE tenants SET demo = true
WHERE id IN ('11111111-1111-4111-8111-111111111111', '22222222-2222-4222-8222-222222222222') AND NOT demo;
