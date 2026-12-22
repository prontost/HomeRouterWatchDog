# Отладочный бэкенд HomeRouterWatchDog

Отладочный бэкенд реального времени для приложения. Он **не является постоянной
инфраструктурой**: по требованию владельца после завершения разработки сервис
`hrwd-probe.service` и `/root/hrwd` удалены с VPS, а в репозитории оставлены исходники и
эта инструкция для повторного развёртывания. Текущие адрес и токен по умолчанию
зашиваются в **debug**-сборку APK автоматически из
`/root/.secrets/HomeRouterWatchDog/backend.env` (рабочая копия секретов с Google Диска,
восстанавливается командой
`rclone copy gdrive:!projects/Github/HomeRouterWatchDog/secrets/ /root/.secrets/HomeRouterWatchDog/`);
в приложении их можно переопределить без пересборки. Release-сборка отладки и бэкенда
не содержит.
Приложение не пишет отладочных файлов на телефоне: зонды, ранние метки старта, краш-отчёты
и результаты команд уходят HTTP-запросами на бэкенд по Tailscale. На VPS события
сохраняются в JSONL-файлы с ротацией — не более **1000 последних записей** на файл.

## Состав

- `server.py` — HTTP-сервер (порт по умолчанию `8787`, адрес привязки из `HRWD_BIND`).
- `hrwd` — CLI оператора: статус, события, краши, очередь команд debug-моста, запуск
  приложения через Termux `am` по SSH. Берёт адрес из `runtime.env`, `HRWD_BASE` или
  текущего Tailscale IP VPS; SSH-параметры телефона можно переопределить `HRWD_PHONE`,
  `HRWD_SSH_KEY`, `HRWD_PKG`.
- `hrwd-probe.service` — systemd-юнит с `EnvironmentFile=-/root/hrwd/runtime.env`.
- `token`, `runtime.env` и `data/` — runtime-секрет, локальная привязка и данные; в Git
  **не коммитятся**. Токен и значения по умолчанию хранятся централизованно в
  `gdrive:!projects/Github/HomeRouterWatchDog/secrets/` (`probe-token.txt`, `backend.env`).
- `/root/hrwd/hrwd defaults` — печатает текущие `HRWD_DEFAULT_ENDPOINT` и
  `HRWD_DEFAULT_TOKEN` (их debug-сборка APK зашивает по умолчанию).

## Развёртывание на новом VPS (адрес не вшит в репозиторий/APK)

Нужны Python 3 и работающий Tailscale на VPS и телефоне. Приложение в обычном режиме
ничего не отправляет; отладочный режим и адрес с токеном включаются владельцем в скрытом
экране настроек (см. ниже).

```bash
# 1. Файлы бэкенда в /root/hrwd (путь фиксирован только для примера, его можно менять).
sudo mkdir -p /root/hrwd
sudo cp debug-backend/server.py /root/hrwd/server.py
sudo cp debug-backend/hrwd /root/hrwd/hrwd
sudo chmod +x /root/hrwd/server.py /root/hrwd/hrwd

# 2. Новый случайный токен (для нового VPS можно сгенерировать новый; обновите в
#    gdrive:!projects/Github/HomeRouterWatchDog/secrets/probe-token.txt и backend.env,
#    в Git не коммитить).
python3 -c 'import secrets; print(secrets.token_urlsafe(24))' | sudo tee /root/hrwd/token >/dev/null
sudo chmod 600 /root/hrwd/token

# 3. Адрес привязки — Tailscale IP именно этого VPS, слушаем только его.
TS_IP=$(tailscale ip -4 | head -n1)
printf 'HRWD_BIND=%s\nHRWD_PORT=8787\n' "$TS_IP" | sudo tee /root/hrwd/runtime.env >/dev/null
sudo chmod 600 /root/hrwd/runtime.env

# 4. systemd-служба.
sudo cp debug-backend/hrwd-probe.service /etc/systemd/system/hrwd-probe.service
sudo systemctl daemon-reload
sudo systemctl enable --now hrwd-probe.service
systemctl status hrwd-probe.service --no-pager
```

Проверка (подставьте адрес из `runtime.env` или используйте локальный CLI, который сам
прочитает `runtime.env`/Tailscale IP):

```bash
curl -s http://$(tailscale ip -4 | head -n1):8787/status
/root/hrwd/hrwd status
/root/hrwd/hrwd events 50
```

## Значения по умолчанию в debug-APK

При сборке `assembleDebug` Gradle автоматически читает (по убыванию приоритета):

1. Gradle-свойства `-PhrwdDefaultEndpoint=... -PhrwdDefaultToken=...`;
2. переменные окружения `HRWD_DEFAULT_ENDPOINT` / `HRWD_DEFAULT_TOKEN`;
3. `/root/.secrets/HomeRouterWatchDog/backend.env` (`HRWD_DEFAULT_ENDPOINT` /
   `HRWD_DEFAULT_TOKEN`) — рабочая копия
   `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`;
4. как fallback, если бэкенд развёрнут заново: `/root/hrwd/runtime.env`
   (`HRWD_BIND` + `HRWD_PORT` → `http://<ip>:<port>`) и `/root/hrwd/token`, либо
   `/root/.secrets/HomeRouterWatchDog/probe-token.txt`.

Значения попадают только в debug-сборку (`BuildConfig.DEFAULT_PROBE_ENDPOINT` и
`BuildConfig.DEFAULT_PROBE_TOKEN`); release их не содержит. В Git токен не записывается.

**Новому агенту / при переносе бэкенда:** значения по умолчанию смотрите в
`gdrive:!projects/Github/HomeRouterWatchDog/secrets/` (`backend.env`, `probe-token.txt`);
после развёртывания нового VPS обновите их там (и в `/root/.secrets/HomeRouterWatchDog/`),
пересоберите debug-APK — новые значения зашьются по умолчанию. Либо сообщите владельцу
новые адрес и токен, либо пропишите их в скрытом диалоге приложения.

## Настройка приложения (обычно ничего вводить не нужно)

В **debug**-сборке уже есть адрес и токен по умолчанию, поэтому владельцу не нужно их вводить:

1. В приложении: **Настройки** → **7 быстрых нажатий по заголовку «Настройки»** (в течение
   5 секунд) — откроется служебный диалог «Отладочный режим».
2. Включить «Включить отладочный режим» — поля адреса и токена уже заполнены дефолтами.
3. Нажать «Сохранить». Настройки применяются сразу, без перезапуска и пересборки:
   в фоне поднимаются зонды, перехват падений и debug-мост.

Если бэкенд перенесён на другой VPS и APK ещё не пересобран, в этом же диалоге можно
вручную заменить адрес (`http://<Tailscale-IP-нового-VPS>:8787`, суффикс `/probe`
допустим — приложение нормализует) и токен (токен шифруется отдельным ключом Android
Keystore, адрес хранится в SharedPreferences). Значения, совпадающие с дефолтом сборки,
не сохраняются как override — после обновления APK с новыми дефолтами они подхватятся
автоматически.

Для возврата в обычный режим в диалоге есть кнопка **«Выйти в обычный режим»** (а на
главном экране при включённой отладке — кнопка «Выйти в обычный режим» рядом с
«Симуляцией»): она выключает и стирает настройки отладки, останавливает debug-мост,
очищает зонды в памяти, снимает перехват падений и скрывает отладочную панель.
«Стереть» в диалоге тоже полностью удаляет адрес/токен и выключает режим. При
выключенном переключателе приложение не отправляет зонды, не перехватывает падения и
не опрашивает сервер; локальных отладочных файлов на телефоне нет.

При переносе бэкенда на другой VPS достаточно развернуть его там по шагам выше, обновить
`backend.env`/`probe-token.txt` в `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`
(и в `/root/.secrets/HomeRouterWatchDog/`) и пересобрать debug-APK (значения зашьются по
умолчанию). Можно также переопределить адрес и токен в скрытом диалоге без пересборки.
Старый сервер после этого можно выключить.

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
