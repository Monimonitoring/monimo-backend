"""Collector 를 건너뛰고 raw 토픽에 레코드를 직접 넣는다 (#310, 파티션 측정).

왜 : 로컬 한 대에서 인스턴스 3,000 이상은 loadgen · Collector CPU 가 먼저 차서 Ingester 한계를 못 잰다.
Collector 를 거친 실제 레코드(샘플링 뒤 모양)를 떠 두고 바이트 그대로 다시 넣으면 CPU 를 덜 쓴다.

  dump   : raw.<신호> 끝에서 레코드를 떠 /pool/<신호>.bin 에 저장한다 (loadgen 을 돌린 직후에)
  replay : 그 레코드를 돌려 가며 키 없이 초당 --rate 개로 --duration 초 동안 넣는다

Kafka 클라이언트는 confluent-kafka(librdkafka, C) 다. 처음엔 kafka-python(순수 파이썬)이었는데 묶기 · 체크섬을
파이썬이 해서 로그 5,000건/초에 부하 도구 CPU 가 113 ~ 138% 였다. 측정 대상(Ingester · ClickHouse)과 CPU 를 나눠 써서 바꿨다

한계 (README 에 같이 적는다)
  - 같은 레코드를 반복한다 : ClickHouse 압축이 실제보다 유리할 수 있다
  - 레코드 안의 시각은 뜬 시각 그대로다 (몇 분 전) : 날짜 파티션 · 1분 집계 구간이 실제보다 좁다
  - 속도가 고르다 : 에이전트 주기에 몰리는 모양은 없다
  - 중복 제거는 Kafka 자리(오프셋) 이름표라 같은 내용도 다 들어간다 (#292)
"""
import argparse
import struct
import sys
import time

from confluent_kafka import Consumer, Producer, TopicPartition


def dump(a) -> None:
    topic = f"raw.{a.signal}"
    c = Consumer({"bootstrap.servers": a.bootstrap, "group.id": "replay-dump", "enable.auto.commit": False})
    parts = c.list_topics(topic, timeout=10).topics[topic].partitions
    per = max(a.count // len(parts), 1)
    tps = []
    for p in parts:
        _, hi = c.get_watermark_offsets(TopicPartition(topic, p), timeout=10)
        tps.append(TopicPartition(topic, p, max(hi - per, 0)))
    c.assign(tps)
    values = []
    idle = 0
    while len(values) < per * len(parts) and idle < 5:
        m = c.poll(1.0)
        if m is None:
            idle += 1
            continue
        if m.error():
            continue
        values.append(m.value())
    c.close()
    if not values:
        sys.exit(f"{topic} 에 레코드가 없다")
    with open(f"{a.pool}/{a.signal}.bin", "wb") as f:
        for v in values:
            f.write(struct.pack(">I", len(v)))
            f.write(v)
    print(f"{topic} : {len(values)}건 · 평균 {sum(map(len, values)) / len(values):.0f}바이트")


def load(path):
    out = []
    with open(path, "rb") as f:
        while head := f.read(4):
            (n,) = struct.unpack(">I", head)
            out.append(f.read(n))
    return out


def replay(a) -> None:
    pool = load(f"{a.pool}/{a.signal}.bin")
    topic = f"raw.{a.signal}"
    # acks=1 : 넣는 쪽 비용을 줄인다. 압축 · 묶기 기다림은 Collector 와 같은 모양으로 잴 때 바꾼다 (#320).
    # 기본은 압축 없음 · 5ms (kafka-python 때와 같은 값)
    p = Producer({"bootstrap.servers": a.bootstrap, "acks": 1, "linger.ms": a.linger_ms, "compression.type": a.compression,
                  "message.max.bytes": 16 << 20, "queue.buffering.max.messages": 1_000_000,
                  "queue.buffering.max.kbytes": 1 << 20})
    stats = open(a.stats, "w") if a.stats else None
    if stats:
        stats.write("t\tsignal\titems_per_s\n")  # ramp_summary.py 가 읽는 꼴. 여기서 항목 = 레코드
    start = time.monotonic()
    sent, i, prev_t, prev_n = 0, 0, 0.0, 0
    while (el := time.monotonic() - start) < a.duration:
        due = int(el * a.rate)
        while sent < due:
            try:
                p.produce(topic, value=pool[i % len(pool)])  # 키 없음 (#306) : 파티션에 고르게 간다
            except BufferError:
                p.poll(0.01)  # 보낼 줄이 찼다. 비우고 다시
                continue
            i += 1
            sent += 1
        p.poll(0)
        if el - prev_t >= 10:
            rate = (sent - prev_n) / (el - prev_t)
            print(f"{el:6.0f}초 · 넣은 레코드 {sent} · {rate:.1f}건/초 (목표 {a.rate:.1f})", flush=True)
            if stats:
                stats.write(f"{el:.0f}\t{a.signal}\t{rate:.1f}\n")
                stats.flush()
            prev_t, prev_n = el, sent
        time.sleep(0.002)
    left = p.flush(30)
    print(f"끝 : {sent}건 · 못 보낸 것 {left}건", flush=True)


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("mode", choices=["dump", "replay"])
    p.add_argument("--signal", required=True, choices=["traces", "metrics", "logs"])
    p.add_argument("--bootstrap", default="kafka:29092")
    p.add_argument("--pool", default="/pool")
    p.add_argument("--count", type=int, default=3000, help="dump : 몇 레코드를 뜨나")
    p.add_argument("--rate", type=float, default=100, help="replay : 초당 레코드")
    p.add_argument("--duration", type=float, default=180)
    p.add_argument("--stats", default="")
    p.add_argument("--compression", default="none", choices=["none", "zstd", "lz4", "snappy", "gzip"],
                   help="replay : 프로듀서 압축 (#320). 압축은 묶음 단위라 --linger-ms 와 같이 본다")
    p.add_argument("--linger-ms", type=int, default=5, help="replay : 묶음을 채우려고 기다리는 최대 ms")
    a = p.parse_args()
    (dump if a.mode == "dump" else replay)(a)


if __name__ == "__main__":
    main()
