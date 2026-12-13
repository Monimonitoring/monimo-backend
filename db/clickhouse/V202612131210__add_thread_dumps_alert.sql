-- 자동 덤프를 부른 경보 사건과 그 지표(CPU · HEAP · GC_TIME). 사람이 뜬 덤프 · 옛 줄은 빈 글자.
-- 경보 내용은 복사하지 않는다 — 주인은 알림 파트 PG alert_events 이고, 화면이 사건 번호로 경보 API 를 읽는다
ALTER TABLE monimo.thread_dumps
    ADD COLUMN IF NOT EXISTS alert_event_uuid String                 DEFAULT '',
    ADD COLUMN IF NOT EXISTS alert_kind       LowCardinality(String) DEFAULT '';
