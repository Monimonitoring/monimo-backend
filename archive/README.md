# Kafka 원본 보관 및 이벤트 이력 조회

기존 Ingester와 별도 그룹 monimo-iceberg-v2로 실행하는 선택형 Python 프로세스다. 기존 서비스 실행이나 배포 설정은 바꾸지 않는다. single은 raw의 logs·metrics·traces 키를 사용하고 split은 raw.logs·raw.metrics·raw.traces 토픽으로 구분한다.

## 재현

이 디렉터리에서 Python 3.12로 실행한다.

    python3.12 -m venv .venv
    source .venv/bin/activate
    pip install -r requirements.txt
    python -m unittest -v test_tier
    python verify.py
    python boundary.py

단위 테스트는 common의 OTLP fixture, 임시 SQLite, 로컬 Iceberg와 chDB를 사용한다. TEST_PG에 비어 있는 일회용 postgresql+psycopg:// DSN을 지정하면 두 작성자의 교차 구간 검증에 해당 DB를 사용한다. 이 테스트는 임시 파일을 가리키는 메타데이터를 남기므로 테스트 전용 DB만 사용한다. verify는 모의 Kafka와 Moto S3에 합성 데이터를 보낸다. boundary는 독립적인 14일 데이터 대조 실험이다.

## 실행과 조회

전용 ClickHouse DB, 빈 Iceberg 저장 경로와 카탈로그를 준비한다. SQLite 파일 경로는 한 호스트에서만 사용한다.

    mkdir -p state
    export ARCHIVE_CATALOG="$PWD/state/catalog.db"
    export ARCHIVE_WAREHOUSE="file://$PWD/state/warehouse"
    export ARCHIVE_BROKERS=localhost:9092
    export ARCHIVE_LAYOUT=single
    export ARCHIVE_CLICKHOUSE=http://localhost:8123/archive
    python archive.py

별도 셸에 같은 환경을 설정한 뒤 UTC Unix 나노초 범위로 조회한다. 결과는 원본 위치(토픽, 파티션, 오프셋, 메시지 내 순번), 이벤트 시각, 서비스명, 로그 심각도·스팬 이름·지표명 순서의 JSON Lines다. 대량 조회 시 결과를 메모리에 모으므로 범위를 좁혀 사용한다.

    python archive.py query 1700000000000000000 1700000060000000000

- Iceberg archive.raw_v2에 원본, 헤더, Kafka 시각, 메시지 내 최소·최대 이벤트 시각을 저장한다. 로그는 관측 시각을 대체값으로 허용한다. 시각 없는 항목과 해석 불가 메시지는 시간 조회에서 제외하고 원본은 보존한다.
- 기준 T는 조회 시각 7일 전이다. [시작,T)는 Iceberg 원본을 다시 풀고 [T,끝)은 별도 ClickHouse archive_event_index에서 FINAL로 읽는다. 늦게 도착한 과거 이벤트도 다음 조회에 포함된다. 시계 차이를 고려해 최근 인덱스에 1시간 여유를 둔다. 7일은 조회 기준이며 자동 삭제는 없다.
- Iceberg → ClickHouse → Kafka 순으로 처리한다. 중간 실패는 재시작 시 재처리한다. 이미 보관한 오프셋도 인덱스를 복구한다. 같은 Kafka 위치의 재전달을 대상으로 한다. 두 저장소의 원자적 스냅샷을 보장하지 않는다.
- 복수 인스턴스는 같은 ARCHIVE_CATALOG (postgresql+psycopg:// DSN)와 S3 경로를 써야 한다. PostgreSQL advisory lock으로 확인과 쓰기를 직렬화한다. 모든 작성자가 참여해야 하며 처리량은 락의 영향을 받는다. 클러스터나 토픽 세대가 바뀌면 카탈로그, 경로, 인덱스 DB를 분리한다.

## 컨테이너

Dockerfile은 런타임만 설치한다. deployment.yaml.example은 자동 배포 대상이 아니다. 전용 이미지 digest, S3 접근용 서비스 계정, 위 환경 변수를 담은 Secret이 필요하다. ARCHIVE_WAREHOUSE는 전용 s3:// 경로, ARCHIVE_ENDPOINT는 S3 호환 테스트 서버에서만 지정한다. 원본 접근을 제한한다. 기본 Kafka 클라이언트는 인증 없는 내부 테스트 브로커용이다. 실환경 배포 및 비용·처리량 검증은 수행하지 않았다.
