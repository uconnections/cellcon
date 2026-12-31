FROM python:3.13-slim

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends openssl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY cellcon_server ./cellcon_server
COPY run_server.py ./run_server.py

ENV CELLCON_HOST=0.0.0.0 \
    CELLCON_PORT=8787 \
    CELLCON_DB_PATH=/data/cellcon.sqlite3 \
    CELLCON_BACKUP_LOCAL_DIR=/backups

VOLUME ["/data", "/backups"]
EXPOSE 8787

CMD ["python3", "run_server.py"]
