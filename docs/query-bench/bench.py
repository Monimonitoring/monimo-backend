"""조회 API 를 기간별로 불러 ClickHouse 실행 시간 · 읽은 행 · 메모리를 잰다 (#289).

  python3 docs/query-bench/bench.py --label idle --reps 5

- 로그인은 application-local.yml 의 로컬 관리자 계정을 읽어서 한다 (값은 찍지 않는다)
- API 호출 하나가 ClickHouse 에 보낸 쿼리는 호출 시작 · 끝 사이에 HTTP 로 들어온 것(interface = 2)으로 묶는다.
  측정 중에는 다른 HTTP 조회가 없어야 한다 (Detector · 화면을 띄우지 않는다)
- 결과 : results/<label>.tsv (호출마다 한 줄)
"""
import argparse
import json
import re
import subprocess
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

BASE = "http://localhost:8080/api/v1"
HERE = Path(__file__).resolve().parent
YML = HERE.parent.parent / "api-server/src/main/resources/application-local.yml"
INTERNAL = {"X-Internal-Token": "local-internal-token"}


def ch(sql: str) -> str:
    return subprocess.run(
        ["docker", "exec", "monimo-dev-clickhouse-1", "clickhouse-client", "--user", "monimo", "--password", "monimo", "-q", sql],
        check=True, capture_output=True, text=True,
    ).stdout.strip()


def login() -> dict:
    text = YML.read_text()
    block = text[text.index("bootstrap-admin:"):]
    email = re.search(r"email:\s*(\S+)", block).group(1)
    password = re.search(r"password:\s*(\S+)", block).group(1).strip("'\"")
    req = urllib.request.Request(f"{BASE}/auth/login", data=json.dumps({"email": email, "password": password}).encode(),
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req) as r:
        token = json.load(r)["data"]["access_token"]
    return {"Authorization": f"Bearer {token}"}


def call(path: str, params: dict, headers: dict):
    q = "&".join(f"{k}={urllib.parse.quote(str(v))}" for k, v in params.items())
    req = urllib.request.Request(f"{BASE}{path}?{q}" if q else f"{BASE}{path}", headers=headers)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read()
            status = r.status
    except urllib.error.HTTPError as e:
        body, status = e.read(), e.code
    except Exception as e:  # 시간 초과 등
        body, status = str(e).encode(), 0
    return status, time.time() - t0, t0, body


def iso(t: datetime) -> str:
    return t.strftime("%Y-%m-%dT%H:%M:%SZ")


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--label", required=True)
    p.add_argument("--reps", type=int, default=5)
    p.add_argument("--only", default="", help="이름에 이 글자가 든 경우만")
    p.add_argument("--ranges", default="1h,24h,7d")
    a = p.parse_args()

    user = login()
    anchor = datetime.strptime((HERE / "anchor.txt").read_text().strip(), "%Y-%m-%d %H:%M:%S").replace(tzinfo=timezone.utc)
    trace_id = ch("SELECT trace_id FROM monimo.spans WHERE service_name = 'bench-gateway' AND start_time > now() - INTERVAL 1 DAY LIMIT 1")
    ranges = {"1h": timedelta(hours=1), "24h": timedelta(days=1), "7d": timedelta(days=7) - timedelta(minutes=1)}

    cases = []
    for rn, span in ranges.items():
        if rn not in a.ranges.split(","):
            continue
        fr, to = iso(anchor - span), iso(anchor)
        base = {"from": fr, "to": to}
        cases += [
            (f"server-map/{rn}", "/server-map", base, user),
            (f"scatter/{rn}", "/traces/scatter", {**base, "service_name": "bench-gateway"}, user),
            (f"heatmap/{rn}", "/traces/heatmap", {**base, "service_name": "bench-gateway"}, user),
            (f"transactions/{rn}", "/traces/transactions", {**base, "service_name": "bench-gateway"}, user),
            (f"errors/{rn}", "/errors", {**base, "service_name": "bench-payment"}, user),
            (f"errors-timeline/{rn}", "/errors/timeline", {**base, "service_name": "bench-payment"}, user),
            (f"url-stats/{rn}", "/stats/urls", {**base, "service_name": "bench-gateway"}, user),
            (f"metrics-series/{rn}", "/metrics/series", {**base, "service_name": "bench-payment", "metric_name": "jvm.memory.used"}, user),
            (f"logs/{rn}", "/logs", {**base, "service_name": "bench-order"}, user),
            (f"logs-search/{rn}", "/logs", {**base, "service_name": "bench-order", "q": "시간 초과"}, user),
            (f"logs-by-trace/{rn}", "/logs", {**base, "trace_id": trace_id}, user),
            (f"service-health(internal)/{rn}", "/internal/service-health", base, INTERNAL),
        ]
    # Detector 내부 문 : Detector 가 실제로 묻는 짧은 구간 (최근 5분)
    short = {"from": iso(anchor - timedelta(minutes=5)), "to": iso(anchor)}
    cases += [
        ("service-health(internal)/5m", "/internal/service-health", short, INTERNAL),
        ("cpu-heap(internal)/5m", "/internal/metrics/cpu-heap", short, INTERNAL),
        ("gc-time(internal)/5m", "/internal/metrics/gc-time", short, INTERNAL),
        ("agents-active(internal)/5m", "/internal/agents/active", short, INTERNAL),
        ("trace-detail", f"/traces/{trace_id}", {}, user),
    ]
    cases = [c for c in cases if a.only in c[0]]

    out = HERE / "results" / f"{a.label}.tsv"
    out.parent.mkdir(exist_ok=True)
    rows = []
    for name, path, params, headers in cases:
        for rep in range(a.reps):
            status, sec, t0, body = call(path, params, headers)
            rows.append((name, rep, status, sec, t0, t0 + sec, body[:200].decode(errors="replace") if status != 200 else ""))
            time.sleep(0.3)
        print(f"{name:34s} {status} 마지막 {sec * 1000:8.0f}ms", flush=True)

    ch("SYSTEM FLUSH LOGS")
    with out.open("w") as f:
        f.write("name\trep\tstatus\tapi_ms\tch_queries\tch_ms\tread_rows\tread_bytes\tmem_bytes\terror\n")
        for name, rep, status, sec, t0, t1, err in rows:
            agg = ch(f"""
                SELECT count(), sum(query_duration_ms), sum(read_rows), sum(read_bytes), max(memory_usage)
                FROM system.query_log
                WHERE type IN ('QueryFinish', 'ExceptionWhileProcessing') AND interface = 2
                  AND event_time_microseconds BETWEEN fromUnixTimestamp64Micro({int(t0 * 1e6)}) AND fromUnixTimestamp64Micro({int(t1 * 1e6) + 1000})
                  AND query NOT LIKE '%SELECT 1%'
            """).split("\t")
            f.write("\t".join([name, str(rep), str(status), f"{sec * 1000:.0f}", *agg, err.replace("\t", " ").replace("\n", " ")]) + "\n")
    print(f"→ {out}")


if __name__ == "__main__":
    import urllib.parse  # noqa: E402

    main()
