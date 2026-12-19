INSERT INTO monimo.metrics_raw (service_name, agent_id, metric_name, metric_type, is_counter, series_hash, attributes, ts, value)
WITH
    toStartOfInterval(toDateTime('{ANCHOR}'), INTERVAL 60 SECOND) - toIntervalDay({DAY}) AS anchor,
    arrayJoin(['bench-gateway', 'bench-order', 'bench-inventory', 'bench-payment']) AS svc,
    arrayJoin(range(125)) AS pod_no,
    (svc, concat(svc, '-', toString(pod_no))) AS pod,
    arrayJoin(range({H} * 60, {H} * 60 + 60)) AS step,
    anchor - toIntervalSecond(60 * (1439 - step)) AS t,
    (cityHash64(pod.2, step) % 1000) / 1000.0 AS jitter,             -- 0.0 ~ 1.0
    pod.2 = 'bench-payment-1' AS leaky,
    map('jvm.gc.name', 'G1 Young Generation', 'jvm.gc.action', 'end of minor GC') AS gc,
    [
        ('jvm.cpu.recent_utilization', 'gauge', 0, map(), 0.08 + 0.25 * jitter),
        ('jvm.memory.used',  'sum', 0, map('jvm.memory.type', 'heap', 'jvm.memory.pool.name', 'G1 Old Gen'),
            if(leaky, 300e6 + 900e6 * step / 1439, 280e6 + 60e6 * jitter)),
        ('jvm.memory.used',  'sum', 0, map('jvm.memory.type', 'heap', 'jvm.memory.pool.name', 'G1 Eden Space'), 40e6 + 160e6 * jitter),
        ('jvm.memory.used',  'sum', 0, map('jvm.memory.type', 'heap', 'jvm.memory.pool.name', 'G1 Survivor Space'), 1e6 + 3e6 * jitter),
        ('jvm.memory.limit', 'sum', 0, map('jvm.memory.type', 'heap', 'jvm.memory.pool.name', 'G1 Old Gen'), 1536e6),
        -- GC 는 15초마다 한 번꼴로 4~18ms (단위는 초, 조회가 ms 로 바꾼다). 총합 · 횟수는 step 에 비례해 오른다
        ('jvm.gc.duration.sum',   'histogram', 1, gc, 0.014 * step + 0.004 * jitter),
        ('jvm.gc.duration.count', 'histogram', 1, gc, toFloat64(step + 1)),
        ('jvm.gc.duration.min',   'histogram', 0, gc, 0.004),
        ('jvm.gc.duration.max',   'histogram', 0, gc, 0.024),
        ('jvm.thread.count', 'sum', 0, map('jvm.thread.daemon', 'true',  'jvm.thread.state', 'runnable'),      10.0),
        ('jvm.thread.count', 'sum', 0, map('jvm.thread.daemon', 'true',  'jvm.thread.state', 'timed_waiting'), toFloat64(14 + cityHash64(pod.2, step, 'th') % 12)),
        ('jvm.thread.count', 'sum', 0, map('jvm.thread.daemon', 'true',  'jvm.thread.state', 'waiting'),       12.0),
        ('jvm.thread.count', 'sum', 0, map('jvm.thread.daemon', 'false', 'jvm.thread.state', 'runnable'),      2.0)
    ] AS series,
    arrayJoin(series) AS m,
    arrayStringConcat(arrayMap(kv -> concat(kv.1, '=', kv.2), arraySort(kv -> kv.1, arrayZip(mapKeys(m.4), mapValues(m.4)))), '\n') AS canon
SELECT
    pod.1, pod.2, m.1, m.2, m.3,
    reinterpretAsUInt64(reverse(substring(SHA256(canon), 1, 8)))     AS series_hash,
    CAST(m.4, 'Map(LowCardinality(String), String)')                 AS attributes,
    t, m.5
FROM system.one
SETTINGS max_insert_threads = 2;