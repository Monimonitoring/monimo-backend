#!/usr/bin/env bash
# 부하 도구의 가짜 서비스 50개를 applications 에 등록하고 샘플링 비율을 준다 (로컬 시험 DB 전용).
#   shop-gateway · shop-order · shop-inventory · shop-payment + svc-005 ~ svc-050, 모두 System 「shop」
#   비율 기본 0.01 (운영과 같게 1%). Collector 는 System 안의 최댓값을 쓰므로(ADR #72) 넷 다 같은 값을 준다
#   Collector 는 비율을 30초마다 다시 읽는다 : 바꾼 뒤 30초 넘게 기다리고 부하를 넣는다
# 표 주인은 인증 설정 파트지만 로컬 시험 DB 에만 넣는다. 운영 · 공유 DB 에는 돌리지 않는다
set -euo pipefail
RATE=${RATE:-0.01}
N=${N:-50}
names="'shop-gateway','shop-order','shop-inventory','shop-payment'"
for i in $(seq 5 "$N"); do names="$names,'svc-$(printf %03d "$i")'"; done
docker exec -i monimo-dev-postgres-1 psql -U monimo -d monimo -v ON_ERROR_STOP=1 -q <<SQL
INSERT INTO applications (name, system)
SELECT n, 'shop' FROM unnest(ARRAY[$names]) AS n
ON CONFLICT (name) DO UPDATE SET deleted_at = NULL;
INSERT INTO application_configs (application_id, sampling_rate)
SELECT id, $RATE FROM applications WHERE name = ANY(ARRAY[$names])
ON CONFLICT (application_id) DO UPDATE SET sampling_rate = EXCLUDED.sampling_rate, updated_at = now();
SELECT count(*) AS services, min(c.sampling_rate), max(c.sampling_rate)
FROM applications a JOIN application_configs c ON c.application_id = a.id WHERE a.name = ANY(ARRAY[$names]);
SQL
