# 「감시 대상 앱 인스턴스 N개인 척」 부하 도구 (컨슈머 랙 고도화 1단계 뒷부분, plan.md)
# 내 컴퓨터에 파이썬 gRPC · OTLP 라이브러리를 깔지 않으려고 컨테이너로 돌린다. monimo-dev 네트워크에서 collector:4317 · kafka:29092 로 붙는다
FROM python:3.12.7-slim
RUN pip install --no-cache-dir grpcio==1.66.2 opentelemetry-proto==1.27.0 kafka-python==2.0.3 confluent-kafka==2.6.1
WORKDIR /app
COPY capture.py loadgen.py replay.py ./
ENTRYPOINT ["python", "-u"]
