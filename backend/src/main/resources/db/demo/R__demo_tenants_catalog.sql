-- Demo master data for both tenants. All names are fictional.
-- Named so that it sorts after R__demo_tenants.sql, which creates the tenants.
-- No stock is seeded here: stock only ever comes from the inventory service, so that
-- every balance has the ledger rows that explain it.

WITH tenant(id) AS (VALUES
    ('11111111-1111-4111-8111-111111111111'::uuid),
    ('22222222-2222-4222-8222-222222222222'::uuid)
), warehouse(code, name) AS (VALUES
    ('WH-MAIN', '본사 창고'),
    ('WH-EAST', '동부 물류센터'),
    ('WH-RETURN', '반품 창고')
)
INSERT INTO warehouses (tenant_id, code, name)
SELECT t.id, w.code, w.name FROM tenant t CROSS JOIN warehouse w
ON CONFLICT (tenant_id, code) DO NOTHING;

WITH tenant(id) AS (VALUES
    ('11111111-1111-4111-8111-111111111111'::uuid),
    ('22222222-2222-4222-8222-222222222222'::uuid)
), item(sku, name, unit, unit_price) AS (VALUES
    ('BEV-001', '생수 500ml 20입', 'BOX', 6500),
    ('BEV-002', '생수 2L 6입', 'BOX', 4800),
    ('BEV-003', '보리차 500ml 24입', 'BOX', 14400),
    ('BEV-004', '탄산수 350ml 24입', 'BOX', 15600),
    ('BEV-005', '캔커피 175ml 30입', 'BOX', 13500),
    ('SNK-001', '쌀과자 12봉', 'BOX', 18000),
    ('SNK-002', '김스낵 20봉', 'BOX', 22000),
    ('SNK-003', '견과 믹스 1kg', 'EA', 12900),
    ('SNK-004', '초코바 48입', 'BOX', 28800),
    ('SNK-005', '건빵 30봉', 'BOX', 15000),
    ('HHD-001', '주방세제 1L', 'EA', 3200),
    ('HHD-002', '세탁세제 3L', 'EA', 9800),
    ('HHD-003', '두루마리 휴지 30롤', 'PACK', 13900),
    ('HHD-004', '키친타월 6롤', 'PACK', 5400),
    ('HHD-005', '종량제 봉투 20L 100매', 'PACK', 49000),
    ('OFC-001', '복사용지 A4 2500매', 'BOX', 23500),
    ('OFC-002', '볼펜 흑색 12자루', 'PACK', 4200),
    ('OFC-003', '포장 테이프 50m 6입', 'PACK', 7800),
    ('OFC-004', '택배 상자 3호 50매', 'PACK', 21000),
    ('OFC-005', '에어캡 롤 50m', 'ROLL', 11500)
)
INSERT INTO items (tenant_id, sku, name, unit, unit_price)
SELECT t.id, i.sku, i.name, i.unit, i.unit_price FROM tenant t CROSS JOIN item i
ON CONFLICT (tenant_id, sku) DO NOTHING;

WITH customer(tenant_id, code, name, credit_limit) AS (VALUES
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0001', '가람마트 본점', 30000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0002', '나래편의점 역삼점', 5000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0003', '다온식자재', 20000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0004', '라온카페 연남점', 3000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0005', '마루슈퍼', 8000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0006', '바른급식센터', 25000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0007', '새봄문구', 4000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0008', '아름약국', 2000000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0009', '자람어린이집', 1500000),
    ('11111111-1111-4111-8111-111111111111'::uuid, 'C-0010', '차오름피트니스', 2500000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0001', '하늘마트', 15000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0002', '한빛사무용품', 6000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0003', '푸른들식당', 4000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0004', '큰솔학원', 3000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0005', '초록마을상회', 7000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0006', '참솔건설 현장사무소', 12000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0007', '은하수게스트하우스', 2000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0008', '여울베이커리', 3500000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0009', '솔바람캠핑장', 5000000),
    ('22222222-2222-4222-8222-222222222222'::uuid, 'C-0010', '별빛독서실', 1000000)
)
INSERT INTO customers (tenant_id, code, name, credit_limit)
SELECT tenant_id, code, name, credit_limit FROM customer
ON CONFLICT (tenant_id, code) DO NOTHING;
