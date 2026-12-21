#!/usr/bin/env python3
"""
Приёмник отладочных зондов HomeRouterWatchDog (запускается на VPS).

Зачем нужен:
- на телефоне нет стабильного adb; приложение в debug-сборке отправляет сюда
  JSON-строки (JSONL) о Wi-Fi, HTTP-запросах, статусах роутера и симуляции;
- сервер пишет строки в файл и в stdout, чтобы оператор мог смотреть их через
  `tail -f` или `journalctl` прямо на VPS, не завися от интернета на телефоне;
- привязка по умолчанию к Tailscale-адресу VPS (100.106.101.104), чтобы не
  открывать порт в публичный интернет.

Запуск:
    python3 scripts/probe_server.py --host 100.106.101.104 --port 8787 \
        --file /tmp/hrwd-probes.jsonl

Проверка:
    curl -s http://100.106.101.104:8787/health
    curl -s http://100.106.101.104:8787/probes | tail -20

Секреты в зонды не попадают: приложение не отправляет логины, пароли и cookie.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# Блокировка нужна, потому что ThreadingHTTPServer обрабатывает запросы
# параллельно, а дописывать файл и читать его лучше последовательно.
WRITE_LOCK = threading.Lock()


class ProbeHandler(BaseHTTPRequestHandler):
    """Обработчик HTTP: POST /probe (приём строк), GET /probes и /health."""

    # Путь к файлу и максимальное число строк для чтения задаются при старте сервера.
    log_path: Path
    max_tail: int = 500

    def do_POST(self) -> None:  # noqa: N802 (имя метода задаёт http.server)
        """Принимает одну или несколько JSONL-строк и сохраняет их в файл."""
        if self.path.rstrip("/") != "/probe":
            self.send_error(404, "Use POST /probe")
            return
        length = int(self.headers.get("Content-Length", "0") or 0)
        # Ограничиваем размер тела, чтобы случайный клиент не заполнил диск.
        if length <= 0 or length > 1_000_000:
            self.send_error(413, "Bad payload size")
            return
        body = self.rfile.read(length).decode("utf-8", errors="replace")
        lines = [line for line in body.splitlines() if line.strip()]
        with WRITE_LOCK:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            with self.log_path.open("a", encoding="utf-8") as fh:
                for line in lines:
                    # Добавляем время приёма на сервере: часы телефона могут быть сбиты.
                    fh.write(f"# recv {dt.datetime.now().isoformat(timespec='seconds')} {line}\n")
        for line in lines:
            print(line, flush=True)
        self.send_response(204)
        self.end_headers()

    def do_GET(self) -> None:  # noqa: N802
        """Отдаёт последние зонды (для быстрой проверки с VPS) или health-check."""
        if self.path.rstrip("/") == "/health":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"ok":true}')
            return
        if self.path.rstrip("/") == "/probes":
            lines = self.read_tail()
            payload = "\n".join(lines).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write(payload)
            return
        self.send_error(404, "Use POST /probe, GET /probes or GET /health")

    def read_tail(self) -> list[str]:
        """Читает последние строки файла; при отсутствии файла возвращает пустой список."""
        with WRITE_LOCK:
            if not self.log_path.exists():
                return []
            with self.log_path.open("r", encoding="utf-8") as fh:
                lines = fh.readlines()
        return [line.rstrip("\n") for line in lines[-self.max_tail:]]

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003
        """Пишет краткий лог запросов в stderr, чтобы не смешивать с JSON-зондами."""
        sys.stderr.write("[probe] %s - %s\n" % (self.address_string(), fmt % args))


def main() -> None:
    """Разбирает аргументы и запускает HTTP-сервер до Ctrl+C."""
    parser = argparse.ArgumentParser(description="HomeRouterWatchDog probe receiver")
    parser.add_argument("--host", default="100.106.101.104", help="Tailscale IP or 0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--file", default="/tmp/hrwd-probes.jsonl")
    parser.add_argument("--max-tail", type=int, default=500)
    args = parser.parse_args()

    ProbeHandler.log_path = Path(args.file)
    ProbeHandler.max_tail = args.max_tail
    server = ThreadingHTTPServer((args.host, args.port), ProbeHandler)
    print(f"Listening on http://{args.host}:{args.port} -> {args.file}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("Stopped", flush=True)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
