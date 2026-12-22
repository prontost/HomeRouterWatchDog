# Отладочный бэкенд HomeRouterWatchDog

Отладочный бэкенд реального времени для debug-сборок приложения. Приложение не пишет
отладочных файлов на телефоне: зонды, ранние метки старта, краш-отчёты и результаты команд
уходят HTTP-запросами на VPS по Tailscale. На VPS события сохраняются в JSONL-файлы с
ротацией — не более **1000 последних записей** на файл.

## Состав

- `server.py` — HTTP-сервер (порт `8787`, слушает Tailscale-адрес VPS).
- `hrwd` — CLI оператора: статус, события, краши, очередь команд debug-моста, запуск
  приложения через Termux `am` по SSH.
- `hrwd-probe.service` — systemd-юнит для автозапуска на VPS.
- `token` и `data/` — runtime-секрет и данные, в Git **не коммитятся** (см. `.gitignore`).

## Развёртывание на VPS

```bash
sudo mkdir -p /root/hrwd
sudo cp debug-backend/server.py /root/hrwd/server.py
sudo cp debug-backend/hrwd /root/hrwd/hrwd
sudo chmod +x /root/hrwd/server.py /root/hrwd/hrwd

# Токен: 32 случайных символа; хранится также в
# gdrive:!projects/notes/secrets/HomeRouterWatchDog/probe-token.txt
python3 -c 'import secrets; print(secrets.token_urlsafe(24))' | sudo tee /root/hrwd/token >/dev/null
sudo chmod 600 /root/hrwd/token

sudo cp debug-backend/hrwd-probe.service /etc/systemd/system/hrwd-probe.service
sudo systemctl daemon-reload
sudo systemctl enable --now hrwd-probe.service
systemctl status hrwd-probe.service --no-pager
```

Проверка:

```bash
curl -s http://100.106.101.104:8787/status
/root/hrwd/hrwd status
/root/hrwd/hrwd events 50
```

## Сборка debug APK с бэкендом

Адрес и токен передаются только при сборке и не хранятся в репозитории:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
TOKEN=$(cat /root/hrwd/token)
./gradlew testDebugUnitTest assembleDebug \
  -PprobeEndpoint=http://100.106.101.104:8787/probe \
  -PprobeToken="$TOKEN"
```

Без `-PprobeEndpoint` APK собирается, но зонды никуда не отправляются (локальных файлов
на телефоне тоже нет). В release-сборке весь код зондов — no-op.

## API

Все эндпоинты кроме `/status` требуют заголовок `X-Hrwd-Token` или `?token=`.

- `POST /probe` — NDJSON-события приложения.
- `POST /crash` — текст отчёта о падении.
- `POST /result` — результат выполненной команды debug-моста.
- `POST /command` — поставить команду в очередь (`{"cmd": "...", "args": {...}}`).
- `GET /commands?wait=N` — long-poll команд (до 25 с).
- `GET /events?limit=N`, `GET /results?limit=N`, `GET /crashes?limit=N` — последние записи.
- `GET /status` — health-check и счётчики.

Команды debug-моста (`hrwd cmd <name> [json]`): `ping`, `state`, `probe`, `diag_test`,
`open_main`, `open_settings`, `clear_probe`, `crash_test`.

## Хранение и ротация

В `/root/hrwd/data/`:

- `events_plain.ndjson` — события приложения (по строке).
- `events.ndjson` — те же события с серверным временем приёма.
- `results.jsonl` — результаты команд.
- `crashes.jsonl` — краш-отчёты (одна JSON-запись на краш).

Каждый файл атомарно перезаписывается при добавлении и содержит не более 1000 последних
записей. Отдельных файлов на телефоне приложение не создаёт.
