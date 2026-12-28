INSERT INTO monimo.spans
(
    trace_id, span_id, parent_span_id, start_time, duration_ns,
    service_name, agent_id, span_name, span_kind, status_code, http_status,
    peer_address, peer_service, attributes,
    `events.ts`, `events.name`, `events.attributes`
)
WITH
    -- 요청 한 건의 공통 값 (n 으로부터 결정되는 가짜 난수라서 다시 넣어도 같은 모양이 나온다)
    toDateTime64('{ANCHOR}', 9) AS anchor,
    addMilliseconds(anchor, -toInt64({DAY} * 86400000 + cityHash64(n, 't') % 86400000)) AS t0,
    (cityHash64(n, 'route') % 100) < 70 AS is_create,
    toMinute(t0) BETWEEN 5 AND 14 AS in_incident,
    (cityHash64(n, 'payfail') % 100) < if(in_incident, 15, 2) AS pay_fail,
    (cityHash64(n, 'notfound') % 100) < 3 AS not_found,
    (cityHash64(n, 'slow') % 100) = 0 AS pay_slow,
    toUInt64(1000000) AS ms,
    -- 구간별 걸린 시간 (나노초)
    (2 + cityHash64(n, 'd1') % 10) * ms AS d_inv_db,
    d_inv_db + (2 + cityHash64(n, 'd2') % 6) * ms AS d_inv,
    if(pay_slow, (800 + cityHash64(n, 'd3') % 1700) * ms, (3 + cityHash64(n, 'd3') % 15) * ms) AS d_pay_db,
    d_pay_db + (3 + cityHash64(n, 'd4') % 8) * ms AS d_pay,
    (1 + cityHash64(n, 'd5') % 6) * ms AS d_sel_db,
    if(is_create, d_inv + d_pay + (4 + cityHash64(n, 'd6') % 12) * ms, d_sel_db + (2 + cityHash64(n, 'd6') % 6) * ms) AS d_order,
    d_order + (2 + cityHash64(n, 'd7') % 6) * ms AS d_gw,
    -- 응답 코드
    toUInt16(multiIf(is_create AND pay_fail, 500, NOT is_create AND not_found, 404, is_create, 201, 200)) AS code,
    toUInt16(if(pay_fail, 500, 200)) AS pay_code,
    toString(100000 + n) AS order_id,
    -- 파드 (서비스마다 2대, 요청마다 한 대로 나뉜다)
    concat('bench-gateway-', toString(cityHash64(n, 'gw') % 125)) AS a_gw,
    concat('bench-order-', toString(cityHash64(n, 'or') % 125)) AS a_or,
    concat('bench-inventory-', toString(cityHash64(n, 'in') % 125)) AS a_in,
    concat('bench-payment-', toString(cityHash64(n, 'pay') % 125)) AS a_pay,
    -- 스팬 목록: (번호, 부모 번호, 시작 오프셋ns, 걸린ns, 서비스, 파드, 이름, 종류, 상태, HTTP코드, 상대주소, 상대서비스, Attribute, 예외여부)
    if(is_create,
        [
            (1, 0, 0,                          d_gw,     'bench-gateway',   a_gw,  'POST /api/orders',        'SERVER', if(code >= 500, 'ERROR', 'UNSET'), code,     '', '',
                map('http.request.method', 'POST', 'http.route', '/api/orders', 'url.path', '/api/orders', 'http.response.status_code', toString(code)), 0),
            (2, 1, ms,                         d_order + ms, 'bench-gateway', a_gw,  'POST',                    'CLIENT', if(code >= 400, 'ERROR', 'UNSET'), code,     'bench-order:8080', 'bench-order',
                map('http.request.method', 'POST', 'url.full', 'http://bench-order:8080/orders', 'server.address', 'bench-order', 'server.port', '8080', 'http.response.status_code', toString(code)), 0),
            (3, 2, 2 * ms,                     d_order,  'bench-order',     a_or,  'POST /orders',            'SERVER', if(code >= 500, 'ERROR', 'UNSET'), code,     '', '',
                map('http.request.method', 'POST', 'http.route', '/orders', 'url.path', '/orders', 'http.response.status_code', toString(code)), 0),
            (4, 3, 3 * ms,                     d_inv + ms, 'bench-order',   a_or,  'POST',                    'CLIENT', 'UNSET',                           200,      'bench-inventory:8080', 'bench-inventory',
                map('http.request.method', 'POST', 'url.full', 'http://bench-inventory:8080/inventory/reserve', 'server.address', 'bench-inventory', 'server.port', '8080', 'http.response.status_code', '200'), 0),
            (5, 4, 4 * ms,                     d_inv,    'bench-inventory', a_in,  'POST /inventory/reserve', 'SERVER', 'UNSET',                           200,      '', '',
                map('http.request.method', 'POST', 'http.route', '/inventory/reserve', 'url.path', '/inventory/reserve', 'http.response.status_code', '200'), 0),
            (6, 5, 5 * ms,                     d_inv_db, 'bench-inventory', a_in,  'UPDATE shop.inventory',   'CLIENT', 'UNSET',                           0,        'mysql:3306', '',
                map('db.system', 'mysql', 'db.name', 'shop', 'db.operation', 'UPDATE', 'db.sql.table', 'inventory', 'db.statement', 'UPDATE inventory SET reserved = reserved + ? WHERE product_id = ?'), 0),
            (7, 3, 5 * ms + d_inv,             d_pay + ms, 'bench-order',   a_or,  'POST',                    'CLIENT', if(pay_fail, 'ERROR', 'UNSET'),    pay_code, 'bench-payment:8080', 'bench-payment',
                map('http.request.method', 'POST', 'url.full', 'http://bench-payment:8080/payments', 'server.address', 'bench-payment', 'server.port', '8080', 'http.response.status_code', toString(pay_code)), 0),
            (8, 7, 6 * ms + d_inv,             d_pay,    'bench-payment',   a_pay, 'POST /payments',          'SERVER', if(pay_fail, 'ERROR', 'UNSET'),    pay_code, '', '',
                map('http.request.method', 'POST', 'http.route', '/payments', 'url.path', '/payments', 'http.response.status_code', toString(pay_code)), toUInt8(pay_fail)),
            (9, 8, 7 * ms + d_inv,             d_pay_db, 'bench-payment',   a_pay, 'INSERT shop.payments',    'CLIENT', 'UNSET',                           0,        'mysql:3306', '',
                map('db.system', 'mysql', 'db.name', 'shop', 'db.operation', 'INSERT', 'db.sql.table', 'payments', 'db.statement', 'INSERT INTO payments (order_id, amount, status) VALUES (?, ?, ?)'), 0)
        ],
        [
            (1, 0, 0,                          d_gw,     'bench-gateway',   a_gw,  'GET /api/orders/{id}',    'SERVER', 'UNSET',                           code,     '', '',
                map('http.request.method', 'GET', 'http.route', '/api/orders/{id}', 'url.path', concat('/api/orders/', order_id), 'http.response.status_code', toString(code)), 0),
            (2, 1, ms,                         d_order + ms, 'bench-gateway', a_gw,  'GET',                     'CLIENT', if(code >= 400, 'ERROR', 'UNSET'), code,     'bench-order:8080', 'bench-order',
                map('http.request.method', 'GET', 'url.full', concat('http://bench-order:8080/orders/', order_id), 'server.address', 'bench-order', 'server.port', '8080', 'http.response.status_code', toString(code)), 0),
            (3, 2, 2 * ms,                     d_order,  'bench-order',     a_or,  'GET /orders/{id}',        'SERVER', 'UNSET',                           code,     '', '',
                map('http.request.method', 'GET', 'http.route', '/orders/{id}', 'url.path', concat('/orders/', order_id), 'http.response.status_code', toString(code)), 0),
            (4, 3, 3 * ms,                     d_sel_db, 'bench-order',     a_or,  'SELECT shop.orders',      'CLIENT', 'UNSET',                           0,        'mysql:3306', '',
                map('db.system', 'mysql', 'db.name', 'shop', 'db.operation', 'SELECT', 'db.sql.table', 'orders', 'db.statement', 'SELECT * FROM orders WHERE id = ?'), 0)
        ]
    ) AS span_list,
    arrayJoin(span_list) AS s,
    lower(concat(leftPad(hex(cityHash64(n, 'trace', 1)), 16, '0'), leftPad(hex(cityHash64(n, 'trace', 2)), 16, '0'))) AS tid,
    addNanoseconds(t0, toInt64(s.3)) AS s_start
SELECT
    tid                                                                      AS trace_id,
    lower(leftPad(hex(cityHash64(n, 'span', s.1)), 16, '0'))                 AS span_id,
    if(s.2 = 0, '', lower(leftPad(hex(cityHash64(n, 'span', s.2)), 16, '0'))) AS parent_span_id,
    s_start                                                                  AS start_time,
    toUInt64(s.4)                                                            AS duration_ns,
    s.5, s.6, s.7, s.8, s.9, s.10, s.11, s.12,
    CAST(s.13, 'Map(LowCardinality(String), String)')                        AS attributes,
    if(s.14 = 1, [addNanoseconds(s_start, toInt64(s.4) - 1000000)], [])     AS `events.ts`,
    if(s.14 = 1, ['exception'], [])                                          AS `events.name`,
    if(s.14 = 1, [map(
        'exception.type', 'com.monimo.shop.payment.PaymentGatewayException',
        'exception.message', '카드사 승인 응답 시간 초과 (PG_TIMEOUT)',
        'exception.stacktrace', 'com.monimo.shop.payment.PaymentGatewayException: 카드사 승인 응답 시간 초과 (PG_TIMEOUT)\n\tat com.monimo.shop.payment.PaymentService.approve(PaymentService.kt:42)\n\tat com.monimo.shop.payment.PaymentController.create(PaymentController.kt:27)'
    )], [])                                                                  AS `events.attributes`
FROM (SELECT number + {DAY} * 1000000000 AS n FROM numbers({N}))
SETTINGS max_insert_threads = 2;