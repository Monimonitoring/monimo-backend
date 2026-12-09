-- 중복 제거 기억(dedup window)을 100 묶음에서 10,000 묶음으로 넓힌다 (#298).
--
-- 100 을 고른 이유(V202610140410)는 "적재 처리기가 1대라 기억이 거의 밀리지 않는다" 였다.
-- 묶음 insert(#293) 뒤로 그 전제가 바뀌었다 : 지금 초당 약 14묶음을 넣으므로 100 은 약 7초치다.
-- 그보다 오래된 묶음이 같은 이름표(토픽-파티션-첫offset-끝offset)로 다시 오면 기억 밖이라 걸러지지 않는다.
--   예 : 긴 ClickHouse 장애 뒤 재처리, 리밸런스로 다른 대가 이어받아 다시 넣는 경우
--
-- 10,000 의 근거
--   - 복제 표 기본값(replicated_deduplication_window)과 ClickPipes 가 쓰는 크기와 같다
--   - 지금 속도로 약 12분치. 파티션을 늘리면 묶음 수가 늘어 짧아지니 그때 다시 본다
--     (정하는 식 : 가장 긴 재처리 시간 × 초당 묶음 수)
--   - 비용 : 표마다 이름표 해시 10,000개를 표 폴더의 deduplication_logs 에 둔다. 행 데이터는 안 든다
--
-- 표 열 군데인 이유는 V202610140410 과 같다 (원본 셋 + MV 연쇄 일곱). MODIFY SETTING 이라 표를 다시 만들지 않는다.
ALTER TABLE monimo.spans             MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.metrics_raw       MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.logs              MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.transactions      MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.heatmap_1m        MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.url_stats_1m      MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.server_map_1m     MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.service_health_1m MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.metrics_1m        MODIFY SETTING non_replicated_deduplication_window = 10000;
ALTER TABLE monimo.metrics_1h        MODIFY SETTING non_replicated_deduplication_window = 10000;
