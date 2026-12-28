-- 로그는 샘플링을 안 거친다 : 실제 요청 5,000건/초 × 요청당 0.67줄(승조 loadgen 실측 단위) = 약 3,350줄/초.
-- 하루 {N}줄을 하루 안에 고르게 흩는다. trace_id 는 앞쪽 1% 만 스팬과 같은 규칙으로 이어 준다
INSERT INTO monimo.logs (trace_id, span_id, ts, service_name, agent_id, logger, thread, level, message, attributes)
WITH
    toDateTime64('{ANCHOR}', 3) AS anchor,
    addMilliseconds(anchor, -toInt64({DAY} * 86400000 + cityHash64(n, 'lt') % 86400000)) AS t,
    ['bench-gateway', 'bench-order', 'bench-inventory', 'bench-payment'][1 + cityHash64(n, 'ls') % 4] AS svc,
    cityHash64(n, 'lv') % 1000 AS r
SELECT
    if(n % 100 = 0, lower(concat(leftPad(hex(cityHash64(intDiv(n, 100) + {DAY} * 1000000000, 'trace', 1)), 16, '0'), leftPad(hex(cityHash64(intDiv(n, 100) + {DAY} * 1000000000, 'trace', 2)), 16, '0'))), ''),
    '',
    t, svc, concat(svc, '-', toString(cityHash64(n, 'lp') % 125)),
    concat('com.monimo.', replaceOne(svc, 'bench-', ''), '.', ['Controller', 'Service', 'Repository', 'Client'][1 + cityHash64(n, 'lg') % 4]),
    concat('http-nio-8080-exec-', toString(1 + cityHash64(n, 'th') % 200)),
    multiIf(r < 5, 'ERROR', r < 30, 'WARN', 'INFO'),
    multiIf(r < 5, concat('요청 처리 실패: 하위 호출 시간 초과 orderId=', toString(n % 1000000)),
            r < 30, concat('재시도 ', toString(1 + n % 3), '회차 orderId=', toString(n % 1000000)),
            concat(['주문 생성 완료', '주문 조회 완료', '재고 예약 완료', '결제 승인 완료'][1 + cityHash64(n, 'lm') % 4], ' orderId=', toString(n % 1000000), ' elapsedMs=', toString(cityHash64(n, 'le') % 300))),
    map('http.route', '/orders')
FROM (SELECT number AS n FROM numbers({N}))
SETTINGS max_insert_threads = 2;
