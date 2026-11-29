-- spans 에 「Collector 가 Kafka 에 넣은 시각」 칸을 더한다 (ADR #75).
--
-- 왜 필요한가 : 수집 지연(에이전트에서 끝난 스팬이 조회될 때까지)을 데이터로 잴 칸이 없었다.
-- 이 칸이 있으면 지연을 두 토막으로 나눠 잰다.
--   앞 토막  published_at - (start_time + duration_ns)  : 에이전트가 모아 보내는 시간 + Collector
--   뒤 토막  Kafka 에서 ClickHouse 까지                   : Ingester 의 컨슈머 랙 게이지(monimo.ingester.consumer.lag.age)
--
-- 왜 「ClickHouse 에 들어간 시각(now64())」 이 아닌가 : 그 값은 insert 할 때마다 달라진다.
-- ClickHouse insert 중복 제거(V202610140410, ADR #67)는 insert 한 번의 내용 전체로 지문을 만들므로,
-- 커밋 전에 죽어 같은 레코드가 다시 들어오면 시각 한 칸 때문에 지문이 달라져 중복을 못 거른다.
-- Kafka 레코드 시각은 레코드에 붙어 있어 다시 읽어도 같다. 그래서 지문이 그대로다.
--
-- 값 : Kafka 레코드 timestamp (토픽 기본 CreateTime = Collector 의 프로듀서가 보낸 시각, 밀리초).
-- 1970-01-01 은 「모름」이다 : 이 칸이 생기기 전 줄 · 시각이 없는 레코드 · DLQ 에서 되넣은 레코드(되넣은 시각이 붙어
-- 수집 지연이 며칠로 보이므로 Ingester 가 일부러 비운다). 읽는 쪽은 published_at > 0 으로 거른다.
-- TTL · 파티션은 그대로 start_time 기준이다.
ALTER TABLE monimo.spans
    ADD COLUMN IF NOT EXISTS published_at DateTime64(3) DEFAULT toDateTime64(0, 3) CODEC(Delta, ZSTD(1));
