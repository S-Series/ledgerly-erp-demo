-- Chart of accounts and one bank account for each demo tenant. All numbers are fictional.
-- A real onboarding flow would create these when a tenant is created; the demo has no such flow.

INSERT INTO accounts (tenant_id, code, name, type, normal_side)
SELECT t.id, a.code, a.name, a.type, a.normal_side
FROM tenants t
CROSS JOIN (VALUES
    ('1100', '보통예금', 'ASSET', 'DEBIT'),
    ('1150', 'PG 미수금(정산 대기)', 'ASSET', 'DEBIT'),
    ('1200', '외상매출금', 'ASSET', 'DEBIT'),
    ('2100', '부가세예수금', 'LIABILITY', 'CREDIT'),
    ('2200', '선수금(미적용 입금)', 'LIABILITY', 'CREDIT'),
    ('4100', '상품매출', 'REVENUE', 'CREDIT'),
    ('4190', '매출환입', 'REVENUE', 'DEBIT')
) AS a(code, name, type, normal_side)
WHERE t.id IN ('11111111-1111-4111-8111-111111111111', '22222222-2222-4222-8222-222222222222')
ON CONFLICT DO NOTHING;

INSERT INTO bank_accounts (tenant_id, account_no, bank_name) VALUES
    ('11111111-1111-4111-8111-111111111111', '110-555-000111', '모의은행'),
    ('22222222-2222-4222-8222-222222222222', '220-555-000222', '모의은행')
ON CONFLICT DO NOTHING;
