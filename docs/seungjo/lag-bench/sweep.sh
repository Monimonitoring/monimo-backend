#!/usr/bin/env bash
# logs 파티션 수 × 묶음 설정을 세 신호 동시 부하로 잰다 (#312, 5단계 마지막).
#
#   POOL=<replay.py dump 폴더> ./docs/seungjo/lag-bench/sweep.sh
#
# 왜 : 4-2(#310)는 logs 파티션 6개를 base 묶음(poll 500)에서 정했다. 묶음을 키우면 덜 필요할 수 있어
#      같은 조건(세 신호 동시)에서 파티션 수와 묶음 설정을 함께 바꿔 가며 버티는 최대 인스턴스를 찾는다
#
# 파티션 수마다
#   1. Ingester 를 멈추고 raw 토픽 셋을 지우고 다시 만든다 (logs 만 그 수, traces · metrics 는 1). **로컬 시험 데이터만**
#   2. 단계(인스턴스 수)마다 설정을 번갈아 Ingester 를 다시 켜고 ramp.sh 로 세 신호를 동시에 넣는다
#   3. 단계가 끝날 때마다 Kafka 는 offset 을 끝으로 옮기고(ramp.sh DRAIN=reset) ClickHouse 표를 비운다
#      : 모든 단계가 빈 표에서 시작한다. 실제보다 머지 부담이 조금 가벼울 수 있다
# 파티션 1 에서 한 설정이 무너지면 그 설정의 위 단계는 건너뛴다 (logs 하나만 넣어도 15000 에서 무너졌다)
# 맥 · Docker 가상 디스크 중 하나라도 MIN_FREE_GB 아래면 멈춘다 (2026-12-12 맥 디스크가 차서 ClickHouse 파트가 깨졌다)
# 끝나면 토픽을 compose 기본값(logs 3 · 나머지 1 · 보관 7일)으로, Ingester 를 기본 설정으로 되돌린다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
POOL=${POOL:?replay.py dump 가 떠 둔 폴더}
PARTS=${PARTS:-"1 2 3 6"}
# 이름:max-poll-records:fetch.min.bytes:fetch.max.wait:max.partition.fetch.bytes
CONFIGS=${CONFIGS:-"mid4m-500ms:5000:4MB:500ms:16777216 min4m-1s:5000:4MB:1s:16777216"}
# 인스턴스:회차
STEPS=${STEPS:-"10000:3 12500:1 15000:1 17500:1 20000:1"}
MIN_FREE_GB=${MIN_FREE_GB:-30}
RETENTION_MS=${RETENTION_MS:-3600000} # 측정 동안만 1시간 : 무너진 단계가 Kafka 에 쌓여도 디스크가 차지 않게
OUT=${OUT:-/tmp/monimo-lag-bench/sweep-$(date +%m%d%H%M)}
mkdir -p "$OUT" && OUT=$(cd "$OUT" && pwd) # docker -v 는 절대 경로만 폴더로 본다 (#310)
K=/opt/kafka/bin/kafka-topics.sh
CH_TABLES="logs spans metrics_raw transactions heatmap_1m metrics_1m metrics_1h server_map_1m service_health_1m url_stats_1m"

ch() { docker exec monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo -q "$1" < /dev/null; }
truncate_ch() { for t in $CH_TABLES; do ch "TRUNCATE TABLE monimo.$t" || { echo "-- $t 를 못 비웠다"; exit 1; }; done; }

recreate() { # $1 토픽 $2 파티션 수 $3 보관 ms
  docker exec monimo-dev-kafka-1 $K --bootstrap-server localhost:29092 --delete --topic "$1" > /dev/null 2>&1
  for _ in $(seq 1 60); do
    docker exec monimo-dev-kafka-1 $K --bootstrap-server localhost:29092 --create --topic "$1" --partitions "$2" \
      --replication-factor 1 --config retention.ms="$3" > /dev/null 2>&1 && return 0
    sleep 1 # 지우기가 끝나기 전에는 만들기를 거부한다
  done
  echo "-- $1 를 다시 못 만들었다"; exit 1
}

ingester() { # $1 concurrency $2 max-poll $3 min-bytes $4 max-wait $5 partition-fetch
  INGESTER_CONCURRENCY=$1 INGESTER_MAX_POLL_RECORDS=$2 INGESTER_FETCH_MIN_BYTES=$3 INGESTER_FETCH_MAX_WAIT=$4 \
    INGESTER_MAX_PARTITION_FETCH_BYTES=$5 INGESTER_LAG_INTERVAL=2s \
    docker compose --profile ingester up -d --no-deps --no-build --force-recreate --wait ingester > /dev/null 2>&1 \
    || { echo "-- Ingester 를 못 띄웠다"; exit 1; }
}

# 남은 GB : 맥 / Docker 가상 디스크. 가상 디스크는 쓰는 만큼 맥 공간을 차지하며 커지므로 둘 다 본다
disks() {
  local mac vm
  mac=$(df -g / | awk 'NR==2{print $4}')
  vm=$(docker run --rm -v /var/lib/docker:/d alpine df -k /d 2> /dev/null | awk 'NR==2{print int($4/1048576)}')
  echo "$mac $vm"
}
disk_guard() { # $1 기록용 이름
  read -r mac vm <<< "$(disks)"
  printf '%s\t%s\t%s\t%s\n' "$(date +%H:%M:%S)" "$1" "$mac" "$vm" >> "$OUT/disk.tsv"
  if [ "${mac:-0}" -lt "$MIN_FREE_GB" ] || [ "${vm:-0}" -lt "$MIN_FREE_GB" ]; then
    echo "-- 디스크가 ${MIN_FREE_GB}GB 아래다 (맥 ${mac}GB · Docker ${vm}GB) : 멈춘다"; exit 1
  fi
}

restore() {
  docker stop monimo-dev-ingester-1 > /dev/null 2>&1
  recreate raw.logs 3 604800000 # compose 기본값과 같게 (ADR #82)
  for t in raw.traces raw.metrics; do recreate "$t" 1 604800000; done
  ingester 3 5000 4MB 500ms 16777216
  echo "== 토픽을 logs 3 · 나머지 1 · 보관 7일로, Ingester 를 기본 설정으로 되돌렸다"
}
trap restore EXIT

printf 'time\twhere\tmac_free_gb\tdocker_free_gb\n' > "$OUT/disk.tsv"
disk_guard start
for p in $PARTS; do
  docker stop monimo-dev-ingester-1 > /dev/null
  recreate raw.logs "$p" "$RETENTION_MS"
  recreate raw.traces 1 "$RETENTION_MS"
  recreate raw.metrics 1 "$RETENTION_MS"
  truncate_ch
  disk_guard "p$p-start"
  echo "== logs 파티션 $p (traces · metrics 1) · concurrency $p"
  failed="" # 파티션 1 에서 무너진 「설정:인스턴스」들. 그보다 큰 인스턴스만 건너뛴다 (같은 인스턴스의 남은 회차는 잰다)
  for st in $STEPS; do
    n=${st%%:*} reps=${st#*:}
    for i in $(seq 1 "$reps"); do
      for c in $CONFIGS; do
        IFS=: read -r name poll minb wait pfetch <<< "$c"
        skip=0
        for f in $failed; do [ "${f%%:*}" = "$name" ] && [ "$n" -gt "${f#*:}" ] && skip=1; done
        if [ "$skip" -eq 1 ]; then
          echo "-- 파티션 1 · $name 은 더 작은 인스턴스에서 무너져 $n 을 건너뛴다"
          continue
        fi
        ingester "$p" "$poll" "$minb" "$wait" "$pfetch"
        out="$OUT/p$p/$name/n$n-r$i"
        echo "== p$p · $name · 인스턴스 $n · 회차 $i/$reps"
        SIGNAL=logs+traces+metrics LOADER=replay POOL="$POOL" STEPS="$n" DRAIN=reset WORKERS=2 \
          OUT="$out" "$HERE/ramp.sh"
        truncate_ch
        disk_guard "p$p-$name-n$n-r$i"
        if [ "$p" -eq 1 ] && grep -q "못 버팀" "$out"/*/summary.txt 2> /dev/null; then
          failed="$failed $name:$n"
        fi
      done
    done
  done
done
echo "== 끝 : $OUT"
