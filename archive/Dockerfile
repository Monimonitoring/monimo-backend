FROM python:3.12-slim
WORKDIR /app
COPY requirements-runtime.txt .
RUN pip install --no-cache-dir -r requirements-runtime.txt
COPY archive.py tier.py events.py ./
USER 65532:65532
ENTRYPOINT ["python","-B","-u","archive.py"]
