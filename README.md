# HomeRouterWatchDog

Нативное Android-приложение на Kotlin для управления домашним интернетом через веб-интерфейс роутера **SK Broadband H734GP** (`http://192.168.35.1`) — полностью офлайн, только по Wi-Fi до роутера.

## Что умеет

- Кнопки **«Включить интернет»** и **«Выключить интернет»** с подтверждением: вход в веб-интерфейс роутера (капча распознаётся локально на устройстве), переключение WAN между DHCP (`autoIp`) и статическим IP (`fixedIp`), перезагрузка и ожидание фактического результата.
- **Без фиксированного таймаута перезагрузки:** ожидание роутера длится до достижения цели или до нового действия. Любое новое действие (кнопка или расписание) отменяет/заменяет предыдущее.
- **Wi-Fi по событиям:** ожидание сети через `NetworkCallback` с редким «пинком» сканированию (`WifiAutoConnect`) без счётчика попыток; автоподключение через `WifiNetworkSuggestion`.
- **Проверка SSID:** подключение к чужой сети прерывает операцию до изменения WAN; если SSID прочитать нельзя — запись в журнал и продолжение.
- **Расписание:** по умолчанию **06:00 — включить**, **22:00 — выключить** ежедневно. Кнопки «+» и «−» позволяют добавлять и удалять действия: ежедневно, по дням недели, каждые N минут (бесконечно) или один раз. Действия выполняются в фоне через `AlarmManager` и foreground-службу.
- **Разрешения до первого использования:** при входе на главный экран мастер последовательно получает все недостающие доступы — runtime-разрешения (геолокация «При использовании» + «Точно», на Android 13+ устройства поблизости и уведомления), точные будильники (Android 12+), исключение из оптимизации батареи и включённую геолокацию. Пока есть недостающий доступ, на экране виден баннер «Продолжить настройку», а ручные действия и добавление расписания не запускаются без завершения мастера.
- **Heartbeat:** запись в журнал во время ожидания раз в N минут (настройка профиля 0–60, по умолчанию 5; 0 — выключено).
- **Честный статус:** пока состояние уточняется или идёт операция, старый статус не показывается — только факт проверки/операции.
- **Журнал:** конкретные строки о Wi-Fi, HTTP-методе/коде/времени ответа, состоянии роутера, причине невыполнения и замене действия; хранится в Room, без паролей и токенов.
- **Профили роутеров:** карточка роутера (`RouterProfile`) в Room + выпадающий список выбора в настройках; общеприложенческий только активный профиль (DataStore). Драйверы моделей подключаются через `RouterDriver` (сейчас `H734GpDriver`), капча и её шаблоны принадлежат драйверу H734GP.
- **Секреты:** логин/пароль роутера и пароль Wi-Fi шифруются Android Keystore (AES-256/GCM); старые данные переносятся миграцией.

## Варианты сборки

| Вариант | Package (applicationId) | Версия | Назначение |
|---|---|---|---|
| **release** | `ru.pront.routercontrol` | `2.2.1` (`versionCode 14`) | Production: только обычный функционал, без отладочного кода, бэкенда, токенов, скрытого диалога и симуляции |
| **debug** | `ru.pront.routercontrol.debug` | `2.2.1-debug` (`versionCode 14`) | Для разработки: ставится рядом с release; содержит отладочный пакет, скрытый жест/диалог, симуляцию и встроенные по умолчанию адрес/токен бэкенда |

Отображаемое имя приложения в обоих вариантах — **«Управление интернетом»**, поэтому в списке приложений их различает только package: release — `ru.pront.routercontrol`, debug — `ru.pront.routercontrol.debug`. `minSdk 26` (Android 8.0+), `targetSdk/compileSdk 34`; проверено на Samsung Galaxy A30 (Android 11) и S23+ (Android 16).

> **Обновление со старой 2.1.0:** в 2.1.0 оба варианта имели один package `ru.pront.routercontrol` и содержали отладочный код в общем `main`. Если новая release-сборка не ставится обновлением поверх старой (например, из-за смены ключа подписи) или после обновления осталась версия 2.1.0, удалите старое приложение и установите `HomeRouterWatchDog-2.2.1.apk` заново. Проверить установленную версию на телефоне через Termux: `pm list packages --show-versioncode | grep routercontrol` (должно быть `versionCode:14`). Обновление с 2.2.0 (та же постоянная подпись) ставится поверх обычным образом.
>
> **Обновление с v1.0.0:** версия 1.0.0 (`versionCode 1`) подписана старым debug-ключом, поэтому release 2.2.1 поверх неё не устанавливается. Её APK сохранён в `gdrive:!projects/Github/HomeRouterWatchDog/backups/HomeRouterWatchDog-1.0.0-versionCode1-debug.apk`. Для безопасной проверки можно временно поставить debug-вариант `ru.pront.routercontrol.debug` рядом с v1; для замены v1 на release её нужно удалить (`adb uninstall ru.pront.routercontrol`), данные v1 при этом удаляются.

### Секретный отладочный режим (только debug)

По умолчанию выключен. Открывается скрытым жестом — **7 быстрых нажатий по заголовку «Настройки»** (в пределах 5 секунд). Адрес и токен отладочного HTTP-бэкенда **зашиты в debug-сборку по умолчанию** и уже подставлены в диалог: адрес берётся из `/root/.secrets/HomeRouterWatchDog/backend.env`, токен — оттуда же или из `probe-token.txt` (рабочая копия секретов с Google Диска). При включённом режиме события, ранние метки, краш-отчёты и ответы на команды моста уходят на бэкенд; локальных отладочных файлов на телефоне нет, на VPS JSONL ротируется до 1000 записей на файл. Значения можно переопределить в диалоге без пересборки (пользовательский токен шифруется Android Keystore). Кнопка «Выйти в обычный режим» возвращает обычный режим; в режиме также доступна кнопка «Симуляция» (фейковые Wi-Fi/драйвер, сценарии normal/slow_router/wifi_missing/other_network/replaced).

**Статус бэкенда:** по требованию владельца после завершения разработки сервис `hrwd-probe.service` остановлен и удалён с VPS, `/root/hrwd` удалён. Исходники, CLI и инструкция повторного развёртывания сохранены в [`debug-backend/`](debug-backend/README.md); секреты (`probe-token.txt`, `backend.env`, ключи подписи) — в `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`.

## Сборка

Linux/VPS (JDK 17, Android SDK `/opt/android-sdk`, Gradle wrapper 8.7). Постоянные ключи и секреты хранятся в `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`; перед сборкой восстановите рабочую копию:

```bash
mkdir -p /root/.secrets/HomeRouterWatchDog
chmod 700 /root/.secrets/HomeRouterWatchDog
rclone copy gdrive:!projects/Github/HomeRouterWatchDog/secrets/ /root/.secrets/HomeRouterWatchDog/
chmod 600 /root/.secrets/HomeRouterWatchDog/*
```

Сборка и тесты (JDK 17, Android SDK `/opt/android-sdk`):

```bash
set -a
. /root/.secrets/HomeRouterWatchDog/release.env
. /root/.secrets/HomeRouterWatchDog/debug.env
set +a

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT=/opt/android-sdk

cd /tmp/opencode/HomeRouterWatchDog
./gradlew clean testDebugUnitTest testReleaseUnitTest assembleRelease assembleDebug --console=plain
```

Тесты: в debug — 34 (включая `DebugConfigTest`), в release — 32 (общие JVM-тесты капчи, протокола, расписания, правил операций и плана разрешений).

Результаты:

- `app/build/outputs/apk/release/app-release.apk` — **release**, package `ru.pront.routercontrol`, версия `2.2.1`; подпись постоянным ключом `hrwd-release`.
- `app/build/outputs/apk/debug/app-debug.apk` — **debug**, package `ru.pront.routercontrol.debug`, версия `2.2.1-debug`; подпись постоянным ключом `hrwd-debug`.

`versionCode` и `versionName` задаются вручную в `app/build.gradle.kts`; автообновление и внутренний контроль версий не внедряются. При смене ключа/подписи разовая переустановка приложения допустима.

### Публикация APK (только Google Drive)

Готовые APK публикуются централизованно в папку проекта на Google Диске:

- `gdrive:!projects/Github/HomeRouterWatchDog/HomeRouterWatchDog-<version>.apk` — release;
- `gdrive:!projects/Github/HomeRouterWatchDog/HomeRouterWatchDog-<version>-debug.apk` — debug.

Перед загрузкой новых файлов устаревшие `.apk` из этой папки удаляются. В `~/storage/shared/Download/HomeRouterWatchDog/` на телефоне APK больше не складывать.

Секреты и пароли подписи (в Git не попадают):

- централизованная копия: `gdrive:!projects/Github/HomeRouterWatchDog/secrets/` (`release.keystore`, `release.env`, `release.keystore.base64`, `debug.keystore`, `debug.env`, `debug.keystore.base64`, `backend.env`, `probe-token.txt`, `README.txt`);
- рабочая копия на VPS: `/root/.secrets/HomeRouterWatchDog/`.

Переменные окружения подписи:

- release: `HRWD_KEYSTORE_FILE`, `HRWD_KEYSTORE_PASSWORD`, `HRWD_KEY_ALIAS`, `HRWD_KEY_PASSWORD`;
- debug: `HRWD_DEBUG_KEYSTORE_FILE`, `HRWD_DEBUG_KEYSTORE_PASSWORD`, `HRWD_DEBUG_KEY_ALIAS`, `HRWD_DEBUG_KEY_PASSWORD`.

CI (`.github/workflows/android.yml`) использует GitHub Secrets `HRWD_KEYSTORE_BASE64`, `HRWD_KEYSTORE_PASSWORD`, `HRWD_KEY_ALIAS`, `HRWD_KEY_PASSWORD`; для постоянной debug-подписи в CI используются `HRWD_DEBUG_KEYSTORE_BASE64`, `HRWD_DEBUG_KEYSTORE_PASSWORD`, `HRWD_DEBUG_KEY_ALIAS`, `HRWD_DEBUG_KEY_PASSWORD`. В CI без локальной папки секретов адрес/токен бэкенда в debug-сборке остаются пустыми, если не задать `HRWD_DEFAULT_ENDPOINT`/`HRWD_DEFAULT_TOKEN`; для локальной сборки они берутся из `backend.env`/`probe-token.txt`.

### Проверка APK перед публикацией

```bash
BT=/opt/android-sdk/build-tools/34.0.0

# Package/version/label: release — ru.pront.routercontrol 2.2.1, debug — ru.pront.routercontrol.debug 2.2.1-debug
$BT/aapt2 dump badging app/build/outputs/apk/release/app-release.apk | grep -E '^package:|^application-label:'
$BT/aapt2 dump badging app/build/outputs/apk/debug/app-debug.apk | grep -E '^package:|^application-label:'

# Подписи: release — C5:0D:0A:...:45:E2 (CN=HomeRouterWatchDog), debug — AE:8E:97:...:11:D7
$BT/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk | grep -E 'DN|SHA-256'
$BT/apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk | grep -E 'DN|SHA-256'

# Release не должен содержать отладочный код/строки/токен/endpoint (вывод пустой)
TOKEN=$(tr -d '\r\n' < /root/.secrets/HomeRouterWatchDog/probe-token.txt)
for d in $(unzip -Z1 app/build/outputs/apk/release/app-release.apk 'classes*.dex'); do
  unzip -p app/build/outputs/apk/release/app-release.apk "$d" | grep -aoE 'DebugConfig|DiagInitProvider|DebugDumpReceiver|Отладочный режим|DEFAULT_PROBE|100\.106\.101\.104' | sort -u || true
  if unzip -p app/build/outputs/apk/release/app-release.apk "$d" | grep -qaF "$TOKEN"; then echo "TOKEN FOUND in $d"; fi
done
```

## Документация

- [`AGENTS.md`](AGENTS.md) — актуальная аннотация v2, строгое правило комментариев, архитектура, сборка и публикация.
- [`docs/HANDOVER.md`](docs/HANDOVER.md) — полная сводка требований и диалога по рефакторингу v2.
- [`debug-backend/README.md`](debug-backend/README.md) — отладочный бэкенд и его повторное развёртывание.
- [`ProjectPromtsLegend.MD`](ProjectPromtsLegend.MD) — дословная история промптов автора (v1).
- [`sessions/README.md`](sessions/README.md) — сохранённая сессия OpenCode в импортируемом формате.

## Безопасность

Логин, пароль роутера и пароль Wi-Fi **не хранятся в репозитории**: они вводятся пользователем в настройках приложения на устройстве и шифруются Android Keystore. Перед использованием на телефоне уже сохранённый в Android профиль Wi-Fi роутера лучше «забыть», чтобы автоподключение работало через предложение приложения. При активном VPN (например, Tailscale) запросы к роутеру могут блокироваться — VPN нужно отключить.
