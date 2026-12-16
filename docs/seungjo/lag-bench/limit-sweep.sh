#!/usr/bin/env bash
# 한도를 건 Ingester 한 대 · 두 대가 어디까지 버티나 (#312, sweep.sh 다음).
#
#   POOL=<replay.py dump 폴더> ./docs/seungjo/lag-bench/limit-sweep.sh
#
# 왜 : sweep.sh(2026-12-13)는 Ingester 에 한도가 없어 맥 자원을 다 썼다 (CPU 약 260% · 컨테이너 약 7GB).
#      EKS 앱 노드(t4g.large = vCPU 2 · 8GB)에 옮길 수 없는 숫자라 한도를 걸고 다시 잰다
#
# A : logs 파티션 A_LOGS 마다 한 대의 한계 (traces · metrics 1)
# B : A 에서 고른 logs 파티션으로 traces 파티션 B_TRACES 마다
#     logs 고르기 = logs 자체가 버틴 최대 인스턴스가 큰 쪽, 같으면 파티션이 적은 쪽 (insert · 메모리를 덜 쓴다)
# C : A · B 에서 고른 파티션으로 Ingester 두 대 (같은 컨슈머 그룹)
#     traces 고르기 = 세 신호 모두 버틴 최대가 큰 쪽, 같으면 파티션이 적은 쪽
#
# 오르기 : 단계를 1회씩 올라간다. 세 신호가 처음 무너진 단계와 그 앞 단계는 REPS 회까지 더 잰다 (1회는 흔들림을 못 가른다)
#          logs 가 무너지면 그 위는 안 잰다 (A 의 고르기는 logs 자체의 한계를 봐야 해서 traces 가 무너져도 logs 가 버티면 더 오른다)
# 단계마다 Kafka offset 을 끝으로 옮기고 ClickHouse 표를 비운다. 맥 · Docker 디스크가 MIN_FREE_GB 아래면 멈춘다
# 끝나면 토픽 파티션 1개 · 보관 7일, 두 번째 Ingester 를 지우고 첫 Ingester 를 한도 없는 기본 설정으로 되돌린다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
POOL=${POOL:?replay.py dump 가 떠 둔 폴더}
PHASES=${PHASES:-"A B C"}
CPUS=${CPUS:-2}
MEM=${MEM:-4g}
JAVA_OPTS=${JAVA_OPTS:-"-XX:MaxRAMPercentage=75"} # 4g 면 힙 약 3GiB
# 묶음 설정 : mid4m-500ms (max-poll-records:fetch.min.bytes:fetch.max.wait:max.partition.fetch.bytes)
# replay 압축 (#320) : ramp.sh 가 읽는다. 압축마다 OUT 을 나눈다
export REPLAY_COMPRESSION=${REPLAY_COMPRESSION:-none} REPLAY_LINGER_MS=${REPLAY_LINGER_MS:-5}
CONFIG=${CONFIG:-"5000:4MB:500ms:16777216"}
A_LOGS=${A_LOGS:-"3 6"}
A_STEPS=${A_STEPS:-"5000 7500 10000 12500 15000"}
B_TRACES=${B_TRACES:-"1 2 3"}
STEP_GAP=${STEP_GAP:-2500}
MIN_STEP=${MIN_STEP:-5000}
REPS=${REPS:-3}
STEP_SEC=${STEP_SEC:-180}
MIN_FREE_GB=${MIN_FREE_GB:-30}
RETENTION_MS=${RETENTION_MS:-3600000}
OUT=${OUT:-/tmp/monimo-lag-bench/limit-$(date +%m%d%H%M)}
mkdir -p "$OUT" && OUT=$(cd "$OUT" && pwd) # docker -v 는 절대 경로만 폴더로 본다 (#310)
K=/opt/kafka/bin/kafka-topics.sh
CH_TABLES="logs spans metrics_raw transactions heatmap_1m metrics_1m metrics_1h server_map_1m service_health_1m url_stats_1m"
IFS=: read -r POLL MINB WAIT PFETCH <<< "$CONFIG"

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

disks() { # 남은 GB : 맥 / Docker 가상 디스크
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

# Ingester 를 $1 대 · concurrency $2 로 띄운다. 한도를 걸고, 메모리 한도를 넘어 죽으면 다시 뜨게 한다 (쿠버네티스처럼)
ingesters_up() {
  docker rm -f monimo-dev-ingester-2 > /dev/null 2>&1
  INGESTER_CPUS=$CPUS INGESTER_MEM_LIMIT=$MEM INGESTER_MEMSWAP_LIMIT=$MEM INGESTER_JAVA_TOOL_OPTIONS=$JAVA_OPTS \
    INGESTER_CONCURRENCY=$2 INGESTER_MAX_POLL_RECORDS=$POLL INGESTER_FETCH_MIN_BYTES=$MINB INGESTER_FETCH_MAX_WAIT=$WAIT \
    INGESTER_MAX_PARTITION_FETCH_BYTES=$PFETCH INGESTER_LAG_INTERVAL=2s \
    docker compose --profile ingester up -d --no-deps --no-build --force-recreate --wait ingester > /dev/null 2>&1 \
    || { echo "-- Ingester 를 못 띄웠다"; exit 1; }
  docker update --restart unless-stopped monimo-dev-ingester-1 > /dev/null
  INGESTERS=monimo-dev-ingester-1 INGESTER_PORTS=18082
  [ "$1" -ge 2 ] || return 0
  # 두 번째 대 : 첫 대의 환경 변수를 그대로 베끼고 에이전트 이름표만 바꾼다. 관리 포트는 18083 으로 연다
  docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' monimo-dev-ingester-1 \
    | sed 's/monimo-ingester-local-1/monimo-ingester-local-2/' | grep -v '^$' > "$OUT/ingester-2.env"
  docker run -d --name monimo-dev-ingester-2 --network monimo-dev --env-file "$OUT/ingester-2.env" \
    --cpus "$CPUS" --memory "$MEM" --memory-swap "$MEM" --restart unless-stopped -p 18083:18082 \
    monimo/ingester:dev > /dev/null || { echo "-- 두 번째 Ingester 를 못 띄웠다"; exit 1; }
  for _ in $(seq 1 120); do
    curl -fs --max-time 1 http://localhost:18083/actuator/health | grep -q '"UP"' && break
    sleep 1
  done
  INGESTERS="monimo-dev-ingester-1 monimo-dev-ingester-2" INGESTER_PORTS="18082 18083"
}

restore() {
  docker rm -f monimo-dev-ingester-2 > /dev/null 2>&1
  docker stop monimo-dev-ingester-1 > /dev/null 2>&1
  # compose 기본값과 같게 : raw.logs 2 · 나머지 1 · 보관 7일, Ingester 는 env 없이 (기본값이 ADR #82 값이다)
  recreate raw.logs 2 604800000
  for t in raw.traces raw.metrics; do recreate "$t" 1 604800000; done
  docker compose --profile ingester up -d --no-deps --no-build --force-recreate --wait ingester > /dev/null 2>&1
  echo "== 토픽을 logs 2 · 나머지 1 · 보관 7일로, Ingester 를 한 대 · 한도 없는 기본 설정으로 되돌렸다"
}
trap restore EXIT

# 한 회차의 판정 : "세신호 logs" (1 = 버팀). summary.txt 의 신호별 판정 칸을 읽는다
verdict() {
  python3 - "$1" << 'PY'
import glob, sys
sig, res = None, {}
for f in glob.glob(f"{sys.argv[1]}/*/summary.txt"):
    for l in open(f):
        if l.startswith("신호 "):
            sig = l.split()[1]
        elif sig and l[:1].isdigit():
            res[sig] = l.rstrip("\n").split("\t")[-1] == "버팀"
print(int(bool(res) and all(res.values())), int(res.get("logs", False)))
PY
}

# raw 토픽 셋의 「디스크 바이트 끝오프셋」 (#320 : 압축하면 레코드당 디스크가 얼마나 주나). 파티션을 다 더한다
topic_size() {
  local t=$1 bytes offs
  bytes=$(docker exec monimo-dev-kafka-1 /opt/kafka/bin/kafka-log-dirs.sh --bootstrap-server localhost:29092 --describe \
    --topic-list "$t" 2> /dev/null | tail -1 | python3 -c 'import json,sys; d=json.load(sys.stdin); print(sum(p["size"] for b in d["brokers"] for l in b["logDirs"] for p in l["partitions"]))')
  offs=$(docker exec monimo-dev-kafka-1 /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:29092 --topic "$t" 2> /dev/null \
    | awk -F: '{s+=$3} END {print s+0}')
  echo "$bytes $offs"
}
sizes() { for t in raw.logs raw.traces raw.metrics; do echo "$t $(topic_size "$t")"; done; }

# 한 회차 : $1 이름 $2 인스턴스 $3 회차. plan.tsv 에 남기고 판정을 돌려준다
step() {
  # all · logs 는 local 이어야 한다 : 경계 반복은 subshell 밖에서 불려 climb 의 판정을 덮어썼다 (짧은 시험에서 logs 가 무너진 뒤에도 더 올랐다)
  local out="$OUT/$1/n$2-r$3" all logs
  # 진행 기록은 stderr 로 : stdout 은 마지막 줄(판정)만 남겨 climb 이 읽는다
  echo "== $1 · 인스턴스 $2 · 회차 $3" >&2
  local before; before=$(sizes)
  INGESTERS="$INGESTERS" INGESTER_PORTS="$INGESTER_PORTS" SIGNAL=logs+traces+metrics LOADER=replay POOL="$POOL" \
    STEPS="$2" STEP_SEC="$STEP_SEC" DRAIN=reset WORKERS=2 OUT="$out" "$HERE/ramp.sh" >&2
  # 이 회차에 쌓인 디스크 바이트 ÷ 레코드 (압축 비교용, size.tsv)
  paste <(echo "$before") <(sizes) | while read -r t b0 o0 _ b1 o1; do
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$1" "$2" "$3" "$t" $((b1 - b0)) $((o1 - o0)) \
      "$(python3 -c "print(round(($b1-$b0)/max($o1-$o0,1),1))")" >> "$OUT/size.tsv"
  done
  truncate_ch >&2
  disk_guard "$1-n$2-r$3" >&2
  read -r all logs <<< "$(verdict "$out")"
  printf '%s\t%s\t%s\t%s\t%s\n' "$1" "$2" "$3" "$all" "$logs" >> "$OUT/plan.tsv"
  echo "$all $logs"
}

# 한 조합을 오른다 : $1 이름 $2 logs 파티션 $3 traces 파티션 $4 대수 $5.. 단계
climb() {
  local name=$1 lp=$2 tp=$3 pods=$4; shift 4
  local conc=$(( (lp > tp ? lp : tp) ))
  conc=$(( (conc + pods - 1) / pods )) # 대마다 맡을 파티션 수 (올림)
  # CONC 를 주면 그 값을 쓴다 (재측정 6단계 : logs 2 · traces 1 을 2대로 나누면 올림이 1 이라 대마다 2코어 중 하나만 쓴다)
  conc=${CONC:-$conc}
  docker rm -f monimo-dev-ingester-2 > /dev/null 2>&1
  docker stop monimo-dev-ingester-1 > /dev/null
  recreate raw.logs "$lp" "$RETENTION_MS"
  recreate raw.traces "$tp" "$RETENTION_MS"
  recreate raw.metrics 1 "$RETENTION_MS"
  truncate_ch
  ingesters_up "$pods" "$conc"
  disk_guard "$name-start"
  echo "== $name : logs $lp · traces $tp · metrics 1 · Ingester $pods 대 · concurrency $conc · 한도 CPU $CPUS · 메모리 $MEM"
  # WARMUP 을 주면 그 인스턴스 수로 한 단계를 먼저 넣고 버린다 (재측정 6단계 : 막 뜬 JVM 은 첫 단계를 크게 못 버텼다)
  [ -n "${WARMUP:-}" ] && step "$name-warmup" "$WARMUP" 1 > /dev/null
  local prev="" bounded=0 all logs reps
  reps=$(seq 2 "$REPS" 2> /dev/null); [ "$REPS" -ge 2 ] || reps="" # 맥의 seq 2 1 은 「2 1」을 낸다
  for n in "$@"; do
    read -r all logs <<< "$(step "$name" "$n" 1 | tail -1)"
    if [ "$all" -eq 0 ]; then
      for i in $reps; do step "$name" "$n" "$i" > /dev/null; done
      [ "$bounded" -eq 0 ] && [ -n "$prev" ] && for i in $reps; do step "$name" "$prev" "$i" > /dev/null; done
      bounded=1
      # MAJORITY=1 이면 logs 를 1회차 하나가 아니라 반복의 과반으로 본다 (첫 회차 하나로 오르기를 멈추지 않게)
      [ "${MAJORITY:-0}" = 1 ] && logs=$(awk -F'\t' -v a="$name" -v b="$n" '$1==a && $2==b {s+=$5; c++} END {print (s*2>c) ? 1 : 0}' "$OUT/plan.tsv")
    fi
    [ "$logs" -eq 0 ] && break
    prev=$n
  done
}

# plan.tsv 에서 이름 $1 의 한계 : "세신호 logs". 세신호는 과반 회차가 버틴 가장 큰 단계, logs 는 1회차가 버틴 가장 큰 단계
limits() {
  python3 - "$OUT/plan.tsv" "$1" << 'PY'
import sys
from collections import defaultdict
runs = defaultdict(list)
logs = {}
for l in open(sys.argv[1]):
    name, n, rep, a, g = l.split()
    if name != sys.argv[2]:
        continue
    runs[int(n)].append(int(a))
    if rep == "1":
        logs[int(n)] = int(g)
held = [n for n, v in runs.items() if sum(v) * 2 > len(v)]
print(max(held, default=0), max((n for n, g in logs.items() if g), default=0))
PY
}
steps_from() { # $1 시작 $2 끝 : STEP_GAP 간격, MIN_STEP 아래는 자른다
  local a=$1; [ "$a" -lt "$MIN_STEP" ] && a=$MIN_STEP
  seq "$a" "$STEP_GAP" "$2" | tr '\n' ' '
}

: > "$OUT/plan.tsv"
printf 'name\tn\trep\ttopic\tbytes\trecords\tbytes_per_record\n' > "$OUT/size.tsv"
printf 'time\twhere\tmac_free_gb\tdocker_free_gb\n' > "$OUT/disk.tsv"
disk_guard start
LP="" TP=1 LA=0 LB=0

if [[ " $PHASES " == *" A "* ]]; then
  best_logs=-1
  for lp in $A_LOGS; do
    # shellcheck disable=SC2086
    climb "A-logs$lp" "$lp" 1 1 $A_STEPS
    read -r all logs <<< "$(limits "A-logs$lp")"
    echo "-- A logs $lp : 세 신호 $all · logs 자체 $logs" | tee -a "$OUT/choice.txt"
    if [ "$logs" -gt "$best_logs" ]; then best_logs=$logs LP=$lp LA=$all; fi # A_LOGS 를 작은 수부터 주면 같을 때 적은 쪽이 남는다
  done
  echo "== A 고름 : logs 파티션 $LP (세 신호 한계 $LA)" | tee -a "$OUT/choice.txt"
fi
LP=${LP:-${B_LOGS:?A 를 건너뛰면 B_LOGS 를 준다}}
[ "$LA" -gt 0 ] || LA=${A_LIMIT:-10000}

if [[ " $PHASES " == *" B "* ]]; then
  best=-1
  for tp in $B_TRACES; do
    # shellcheck disable=SC2046
    climb "B-logs$LP-traces$tp" "$LP" "$tp" 1 $(steps_from $((LA - STEP_GAP)) $((LA + 2 * STEP_GAP)))
    read -r all _ <<< "$(limits "B-logs$LP-traces$tp")"
    echo "-- B traces $tp : 세 신호 $all" | tee -a "$OUT/choice.txt"
    if [ "$all" -gt "$best" ]; then best=$all TP=$tp LB=$all; fi
  done
  echo "== B 고름 : traces 파티션 $TP (세 신호 한계 $LB)" | tee -a "$OUT/choice.txt"
fi
TP=${B_TRACES_PICK:-$TP}
[ "$LB" -gt 0 ] || LB=$LA

if [[ " $PHASES " == *" C "* ]]; then
  top=$((LB * 2)); [ "$top" -gt 30000 ] && top=30000
  # shellcheck disable=SC2046
  # C_STEPS 를 주면 그 단계만 오른다 (재측정 6단계 : 목표 위 단계만 · 장애 시험은 한 단계만)
  climb "C-logs$LP-traces$TP-pods2" "$LP" "$TP" 2 ${C_STEPS:-$(steps_from "$LB" "$top")}
  read -r all _ <<< "$(limits "C-logs$LP-traces$TP-pods2")"
  echo "== C : Ingester 두 대 · 세 신호 한계 $all (한 대 $LB)" | tee -a "$OUT/choice.txt"
fi
echo "== 끝 : $OUT"
