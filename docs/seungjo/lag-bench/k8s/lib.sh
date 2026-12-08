# 로컬 쿠버네티스(docker-desktop)용 랙 측정 공통 함수. compose 판(../restart_lag.sh · ../lag_fault.sh)과 같은 값을 같은 방식으로 읽는다
#
# compose 와 다른 것
#   - Ingester · API server 는 port-forward 로 붙는다 (호스트 포트가 없다)
#     파드가 바뀌면 port-forward 가 끊기므로 되살리는 고리로 띄운다. 끊긴 동안 읽기는 빈 칸 = compose 의 「못 읽음」과 같다
#   - docker exec 대신 kubectl exec (Postgres · Kafka)
#   - 부하 도구는 apm 네임스페이스의 파드로 띄운다 (Collector 를 클러스터 안 주소로 부른다)
# 이 파일은 source 로만 쓴다
set -uo pipefail

[ "$(kubectl config current-context)" = docker-desktop ] || { echo "✗ docker-desktop 에서만 돈다 (지금 $(kubectl config current-context))" >&2; exit 1; }

APM=apm
DATA=data
ING_PORT=${ING_PORT:-28082}   # Ingester 관리 포트 18082 를 여기로
API_PORT=${API_PORT:-28080}   # API server 8080 을 여기로
INGESTER=localhost:$ING_PORT
API=localhost:$API_PORT
TOKEN=$(kubectl -n $APM get secret monimo-tokens -o jsonpath='{.data.MONIMO_INTERNAL_TOKEN}' | base64 -d)
PF_PIDS=()

fail() { echo "✗ $1" >&2; exit 1; }

# 끊기면 0.5초 뒤 다시 붙는 port-forward. 서비스로 걸어도 실제로는 파드 하나에 붙어서, 그 파드가 죽으면 끊긴다
pf_start() {
  local svc=$1 ports=$2
  ( while :; do kubectl -n $APM port-forward "svc/$svc" "$ports" > /dev/null 2>&1; sleep 0.5; done ) &
  PF_PIDS+=($!)
  disown $!   # 끝낼 때 「Terminated」 줄이 찍히지 않게
}
pf_stop() {
  local p
  for p in "${PF_PIDS[@]:-}"; do [ -n "$p" ] && { pkill -P "$p" 2> /dev/null; kill "$p" 2> /dev/null; }; done
  PF_PIDS=()
}
pf_up() {   # Ingester · API server 둘 다 붙을 때까지 (최대 30초)
  pf_start ingester "$ING_PORT:18082"
  pf_start api-server "$API_PORT:8080"
  local _
  for _ in $(seq 1 60); do
    curl -fs --max-time 1 "http://$INGESTER/actuator/health" > /dev/null 2>&1 \
      && curl -fs --max-time 1 -o /dev/null "http://$API/readyz" 2> /dev/null && return 0
    sleep 0.5
  done
  fail "port-forward 로 Ingester($ING_PORT) · API server($API_PORT) 에 못 붙었다"
}

# 한 시점의 값. 못 읽으면 빈 칸 (0 으로 치지 않는다 : 「못 읽음」 과 「0」 은 다르다)
gauge() {   # $1 = 게이지 이름, $2 = tag (없으면 빈 글자)
  local q=""; [ -n "${2:-}" ] && q="?tag=$2"
  curl -fs --max-time 2 "http://$INGESTER/actuator/metrics/$1$q" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true
}
max_lag_age() {   # 세 토픽 중 가장 늦은 lag.age. 하나도 못 읽으면 빈 칸
  local m="" a tp
  for tp in raw.traces raw.metrics raw.logs; do
    a=$(gauge monimo.ingester.consumer.lag.age "topic:$tp")
    [ -n "$a" ] && m=$(python3 -c "print(max(float('${m:-0}'),$a))")
  done
  echo "$m"
}
selfcheck() {   # 자기 점검 ingester 항목 : ok · error · age_sec · max_sec 를 탭으로. 못 부르면 빈 칸 넷
  curl -fs --max-time 3 -H "X-Internal-Token: $TOKEN" "http://$API/api/v1/internal/self-check" \
    | python3 -c 'import json,sys; i=json.load(sys.stdin)["data"]["ingester"]; print("\t".join(str(i.get(k) if i.get(k) is not None else "") for k in ("ok","error","age_sec","max_sec")))' 2> /dev/null \
    || printf '\t\t\t\n'
}

# 부하 도구(../loadgen) 파드. 이미지는 내 Docker 의 monimo-lag-loadgen:dev 를 그대로 쓴다 (받아 오지 않는다)
# hostPath 는 docker-desktop 이 맥 폴더를 그대로 보여 준다 : 원본은 /templates, 기록은 /out
loadgen_start() {   # $1 = 파드 이름, $2 = 원본 폴더, $3 = 기록 폴더, 나머지 = loadgen.py 인자
  local name=$1 templates=$2 out=$3; shift 3
  local args="" a
  for a in loadgen.py --collector collector.$APM.svc.cluster.local:4317 "$@"; do args="$args, \"$a\""; done
  kubectl -n $APM delete pod "$name" --ignore-not-found --wait=true > /dev/null 2>&1
  kubectl -n $APM apply -f - > /dev/null <<YAML || fail "부하 파드 $name 를 못 띄웠다"
apiVersion: v1
kind: Pod
metadata:
  name: $name
  labels: { app.kubernetes.io/part-of: monimo-lag-bench }
spec:
  restartPolicy: Never
  containers:
    - name: loadgen
      image: monimo-lag-loadgen:dev
      imagePullPolicy: Never
      args: [${args#, }]
      volumeMounts:
        - { name: templates, mountPath: /templates, readOnly: true }
        - { name: out, mountPath: /out }
  volumes:
    - { name: templates, hostPath: { path: "$templates", type: Directory } }
    - { name: out, hostPath: { path: "$out", type: DirectoryOrCreate } }
YAML
  kubectl -n $APM wait --for=condition=Ready "pod/$name" --timeout=60s > /dev/null || fail "부하 파드 $name 가 안 떴다"
}
loadgen_stop() {   # $1 = 파드 이름, $2 = 로그를 남길 파일
  kubectl -n $APM logs "$1" > "$2" 2>&1 || true
  kubectl -n $APM delete pod "$1" --ignore-not-found --wait=false > /dev/null 2>&1 || true
}

# 가짜 서비스를 등록하고 샘플링 비율을 준다 (../loadgen/register_services.sh 와 같은 SQL, 로컬 시험 DB 전용)
register_services() {   # $1 = 서비스 수 (기본 50), $2 = 비율 (기본 0.01)
  local n=${1:-50} rate=${2:-0.01} names="'shop-gateway','shop-order','shop-inventory','shop-payment'" i
  for i in $(seq 5 "$n"); do names="$names,'svc-$(printf %03d "$i")'"; done
  kubectl -n $DATA exec -i postgres-0 -- psql -U monimo -d monimo -v ON_ERROR_STOP=1 -q <<SQL
INSERT INTO applications (name, system)
SELECT n, 'shop' FROM unnest(ARRAY[$names]) AS n
ON CONFLICT (name) DO UPDATE SET deleted_at = NULL;
INSERT INTO application_configs (application_id, sampling_rate)
SELECT id, $rate FROM applications WHERE name = ANY(ARRAY[$names])
ON CONFLICT (application_id) DO UPDATE SET sampling_rate = EXCLUDED.sampling_rate, updated_at = now();
SQL
}
