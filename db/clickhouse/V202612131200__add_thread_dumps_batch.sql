-- 스레드 덤프 묶음 : 요청 한 번에 여러 장을 뜨고 장마다 한 줄을 넣는다. 같은 묶음은 batch_uuid 로 묶는다.
-- 옛 줄은 DEFAULT 로 1장 묶음이 된다(batch_uuid = dump_uuid). 그래서 옛 링크(dump_uuid)로 묶음 상세가 그대로 열린다.
--
-- taken_at        : 그 장을 실제로 뜬 시각(Extension). 장 사이 cpu= 차이를 실제 간격으로 나누는 데 쓴다
-- requested_count : 요청한 장 수. 덜 뜬 묶음("3장 중 2장")을 알아보려고 둔다
-- interval_ms     : 요청한 장 사이 간격
ALTER TABLE monimo.thread_dumps
    ADD COLUMN IF NOT EXISTS batch_uuid      String        DEFAULT dump_uuid,
    ADD COLUMN IF NOT EXISTS seq             UInt8         DEFAULT 1,
    ADD COLUMN IF NOT EXISTS taken_at        DateTime64(3) DEFAULT requested_at,
    ADD COLUMN IF NOT EXISTS requested_count UInt8         DEFAULT 1,
    ADD COLUMN IF NOT EXISTS interval_ms     UInt32        DEFAULT 0;
