# AGENTS.md — HomeRouterWatchDog

> Навигация и «память» проекта для разработчиков и ИИ-агентов.  
> Первоисточник намерений автора — [`ProjectPromtsLegend.MD`](ProjectPromtsLegend.MD) (промпты приведены дословно).  
> Репозиторий: <https://github.com/prontost/HomeRouterWatchDog>  
> Автор: **prontost**. Техническое имя Android-проекта внутри Gradle: `RouterControl`; `applicationId` release — `ru.pront.routercontrol`, debug — `ru.pront.routercontrol.debug`.

---

## 0. Аннотация приложения (v2, актуальное состояние)

**HomeRouterWatchDog** — офлайн Android-приложение для управления домашним интернетом через веб-интерфейс роутера. Одна установка рассчитана на один роутер, но внутри построена как «конструктор»: карточка роутера (`RouterProfile`) хранит адрес, SSID, тайминги и `driverId`, а протокол конкретной модели вынесен в отдельный драйвер (`RouterDriver` → `H734GpDriver`). Сейчас поддержан один драйвер — SK Broadband H734GP (прошивка 1.10.01); капча и её 152 образца/шаблоны принадлежат только этому драйверу (`router/h734gp/captcha`) и не являются общеприложенческой функцией.

Ключевые свойства v2:
- **Имя приложения:** отображается как «Управление интернетом» (`@string/app_name`) без префикса Debug в обоих вариантах.
- **Два варианта сборки (v2.2.1):**
  - **release** — `ru.pront.routercontrol`, `versionName 2.2.1` (`versionCode 14`), постоянная release-подпись (`hrwd-release`); только production-код: без `debug/`, бэкенда, токенов, скрытого диалога, симуляции, debug-панели и раннего перехвата падений;
  - **debug** — `ru.pront.routercontrol.debug`, `versionName 2.2.1-debug` (`versionCode 14`), постоянная debug-подпись (`hrwd-debug`), ставится рядом с release; содержит весь отладочный пакет, скрытый жест/диалог, симуляцию, debug-мост и зашитые адрес/токен бэкенда по умолчанию.
- **Доставка APK (только Google Drive):** готовая пара кладётся в `gdrive:!projects/Github/HomeRouterWatchDog/` (папка проекта Github на Диске) под именами `HomeRouterWatchDog-<version>.apk` (release) и `HomeRouterWatchDog-<version>-debug.apk` (debug); устаревшие APK из этой папки удаляются. На телефон в `~/storage/shared/Download/HomeRouterWatchDog/` APK больше не складывать — только централизованная папка проекта на Диске.
- **Обновление со старой 2.1.0:** в 2.1.0 оба варианта имели один package `ru.pront.routercontrol` и отладочный код в общем `main`. Если release не установился обновлением поверх старой версии или после обновления осталась 2.1.0 (`versionCode 12`), удалить старое приложение и поставить `HomeRouterWatchDog-2.2.1.apk` заново. Обновление с 2.2.0 (та же постоянная подпись) ставится поверх обычным образом. Проверка на телефоне через Termux: `pm list packages --show-versioncode | grep routercontrol` → для 2.2.1 `versionCode:14`; release имеет package `ru.pront.routercontrol`, debug — `ru.pront.routercontrol.debug` (отображаемое имя у обоих одинаковое — «Управление интернетом»).
- **Обновление с v1.0.0:** `ru.pront.routercontrol` `versionCode 1` подписан старым debug-ключом (`75d51902…`), отличным от `hrwd-release`, поэтому release 2.2.1 поверх него не ставится (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). APK сохранён в `gdrive:!projects/Github/HomeRouterWatchDog/backups/HomeRouterWatchDog-1.0.0-versionCode1-debug.apk` (SHA-256 `ccf0c9d1…`). Безопасная проверка новой версии на A30 — временно поставить `HomeRouterWatchDog-2.2.1-debug.apk` рядом (`ru.pront.routercontrol.debug`), не трогая v1; для установки release v1 нужно удалить (`adb uninstall ru.pront.routercontrol`, данные v1 теряются; при необходимости сохранить их через `adb exec-out run-as ru.pront.routercontrol tar cf - .`, т.к. v1 `debuggable`). Проверено на Galaxy A30 (Android 11): release 2.2.1 установлен и работает.
- **Профили и настройки:** в Room хранятся `router_profiles`, `schedule_actions` (FK → профиль, CASCADE), `operation_logs`; в DataStore — только `active_profile_id`. В настройках сверху выпадающий список карточек (сейчас одна), ниже — поля выбранной карточки. Добавления/удаления карточек в UI нет, но схема БД к нему готова.
- **Секреты:** логин/пароль роутера и пароль Wi-Fi шифруются Android Keystore (AES-256/GCM) в `KeystoreSecretStore` (`SharedPreferences("router_secrets_v2")`); старые plaintext-данные переносятся одноразовой миграцией `LegacyMigration` и больше не читаются.
- **Операции:** ручные и плановые действия идут через `OperationService` (foreground) → `OperationCoordinator`. Любое новое действие отменяет/заменяет предыдущее (кнопки «Отменить» нет). Фиксированного таймаута перезагрузки нет: ожидание длится до достижения цели или нового действия. Wi-Fi ожидается по событию `NetworkCallback` (`WifiPresence.awaitWifi`) с редким «пинком» сканированию (`WifiAutoConnect.nudgeReconnect`, интервал `wifiNudgeIntervalSec`), без счётчика попыток.
- **SSID:** при подключении к сети с другим именем операция прерывается до входа и изменения WAN; если SSID прочитать нельзя — один раз пишется в журнал и операция продолжается.
- **Heartbeat:** настройка профиля `heartbeatMinutes` (0–60, по умолчанию 5; 0 — выключено); во время ожидания раз в N минут пишется конкретная строка в журнал.
- **Журнал:** Room + `OperationLog`; конкретные строки вида «Wi-Fi: «…» появился», «Роутер отвечает: HTTP GET /first.asp → 200 за N мс», «Действие «…» не совершено из-за: …», «Вступило в силу новое действие …».
- **Отладка (секретный runtime-режим владельца, только debug-вариант):** по умолчанию выключен; открывается скрытым жестом — 7 быстрыми нажатиями по заголовку «Настройки» за 5 секунд (`SettingsActivity` + `DiagHooks` из `src/debug`; в release `DiagHooks` — no-op). **Адрес и токен бэкенда по умолчанию зашиты в debug-сборку** (`BuildConfig.DEFAULT_PROBE_ENDPOINT`/`DEFAULT_PROBE_TOKEN`): Gradle берёт их из `/root/.secrets/HomeRouterWatchDog/backend.env` (`HRWD_DEFAULT_ENDPOINT`/`HRWD_DEFAULT_TOKEN`) или `/root/.secrets/HomeRouterWatchDog/probe-token.txt`, либо из `/root/hrwd/runtime.env` + `/root/hrwd/token` на VPS (если бэкенд развёрнут), либо из `-PhrwdDefaultEndpoint`/`-PhrwdDefaultToken` или env `HRWD_DEFAULT_ENDPOINT`/`HRWD_DEFAULT_TOKEN`; в Git токен не коммитится. В служебном диалоге значения уже подставлены — владельцу достаточно включить переключатель и сохранить; их можно переопределить runtime (без пересборки), пользовательский токен шифруется отдельным ключом Android Keystore (`DebugConfig`). Совпадающие с дефолтом значения не сохраняются как override. **Статус бэкенда:** по требованию владельца после завершения разработки `hrwd-probe.service` остановлен и удалён, `/root/hrwd` удалён; код и порядок повторного развёртывания — [`debug-backend/README.md`](debug-backend/README.md), секреты (`probe-token.txt`, `backend.env`) — в `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`. `ProbeLogger`, `CrashReporter`, `EarlyDiag`, `DebugBridge`, `DebugDumpReceiver` и `DebugSimulation` есть только в debug-сборке и работают при включённом флаге; локальных отладочных файлов на телефоне нет. При включённом режиме JSONL-события, ранние метки, краш-отчёты и ответы на команды моста уходят на бэкенд по Tailscale; данные на VPS ротируются до 1000 записей на файл. Возврат в обычный режим — кнопка «Выйти в обычный режим» в скрытом диалоге и на главном экране (видна только при включённой отладке): очищает настройки, немедленно останавливает debug-мост (`DebugBridge.stop`), очищает зонды, восстанавливает системный обработчик падений (`CrashReporter.uninstall`) и скрывает панель. При включённом режиме на главном экране видна кнопка «Симуляция» (`DebugSimulation`, фейковые Wi-Fi/драйвер, сценарии normal/slow_router/wifi_missing/other_network/replaced).
- **Расписание, вкл. Android 11/16:** карточка со списком действий, кнопками «+»/«−»; для Android 12+ при отсутствии разрешения используется отложенный будильник. Общий баннер разрешений и мастер вынесены из карточки расписания на главный экран.
- **Разрешения перед первым использованием (v2.2.1):** на главный экран добавлен баннер и централизованный мастер (`permissions/AppPermissions` + `MainActivity`). При первом входе (и перед ручным действием/добавлением расписания, если пользователь отложил мастер) последовательно выдаются: runtime-разрешения одним системным запросом — `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION` («При использовании»/«Точно»), на Android 13+ `NEARBY_WIFI_DEVICES` и `POST_NOTIFICATIONS`; затем `SCHEDULE_EXACT_ALARM` (Android 12+); затем исключение из оптимизации батареи; затем включённая системная геолокация. Пока есть недостающие доступы, баннер «Продолжить настройку» остаётся видимым, а операции и расписание не запускаются. Шаги и подписи поясняют, зачем доступ нужен; при отказе предлагаются «Повторить» или настройки приложения. План шагов (`AppPermissions.missingSteps`) покрыт JVM-тестом.
- **Сборка и CI:** Gradle wrapper 8.7, Kotlin 1.9.24, AGP 8.5.2, JDK 17, `minSdk 26`, `targetSdk/compileSdk 34`; Room 2.6.1 + KSP, DataStore 1.1.1. CI — `.github/workflows/android.yml`. Release-подпись берёт `HRWD_KEYSTORE_FILE`, `HRWD_KEYSTORE_PASSWORD`, `HRWD_KEY_ALIAS`, `HRWD_KEY_PASSWORD`; debug-подпись — `HRWD_DEBUG_KEYSTORE_FILE`, `HRWD_DEBUG_KEYSTORE_PASSWORD`, `HRWD_DEBUG_KEY_ALIAS`, `HRWD_DEBUG_KEY_PASSWORD`. Постоянные ключи, пароли, `backend.env` и `probe-token.txt` лежат в `gdrive:!projects/Github/HomeRouterWatchDog/secrets/`, рабочая копия на VPS — `/root/.secrets/HomeRouterWatchDog/` (в Git не попадают). `versionCode`/`versionName` меняются вручную в `app/build.gradle.kts`; автообновление и внутренний контроль версий не внедряются. Переустановка приложения при смене ключей/подписей допустима.
- **Разделы 1–8 ниже** — историческая документация v1 (промпты, как создавался проект, старые классы `RouterClient`, `InternetSwitchUseCase`, `ScheduleStore`, `rebootTimeoutSec` и т.п.). Там, где они противоречат этой аннотации, источник истины — код v2 и данный раздел.

### Обязательное правило комментариев (строго)

В этом репозитории **каждый блок и каждая логическая группа кода обязаны иметь комментарии**. Не допускается оставлять блок без объяснения. Комментарий должен отвечать на вопросы:
1. **Зачем** этот блок/класс/функция существует (назначение);
2. **Как связан** с остальными частями (кто его вызывает, что он вызывает, где хранятся данные);
3. **Как работает** (последовательность шагов, условия, крайние случаи);
4. **Почему так спроектировано** (почему выбран такой подход, а не альтернативный; какие ограничения Android/роутера).

Правила распространяются на Kotlin-код (`main` и `test`), XML-разметку (группы полей/экранов), Gradle-скрипты, манифест, CI-workflow и вспомогательные скрипты (`scripts/*`). KDoc класса не заменяет комментарии к крупным блокам внутри методов: перед циклами, ветвлениями, шагами сценария, обработкой ошибок и нетривиальными вычислениями нужны пояснения. При изменении кода комментарии обновляются вместе с ним; устаревший или неверный комментарий считается дефектом.

---

## 1. Зачем создан проект

Домашний интернет подключён через роутер **SK Broadband H734GP** (`http://192.168.35.1`). Автор вручную ограничивал детям доступ в интернет: заходил с телефона в веб-интерфейс роутера, вводил логин, пароль и капчу, переключал режим WAN между «статическим IP» (интернет пропадает) и «динамическим IP / DHCP» (интернет возвращается), сохранял настройку и перезагружал роутер.

**HomeRouterWatchDog** — нативное Android-приложение на Kotlin, которое полностью автоматизирует этот сценарий:

- две кнопки — **«Включить интернет»** и **«Выключить интернет»** (с подтверждением);
- **расписание**: по умолчанию каждые сутки **в 06:00 включать** интернет и **в 22:00 выключать**, плюс добавление/удаление действий кнопками **«+»** и **«−»** с периодичностью вплоть до бесконечной;
- индикатор-лампочка и честный фактический статус роутера;
- работа **полностью офлайн**: только Wi-Fi до роутера, без облака;
- локальное распознавание капчи на устройстве;
- автоматическое переподключение телефона к Wi-Fi роутера после его перезагрузки.

**Железо-носитель:** старый Samsung **Galaxy A30 (SM-A305N)**, выделенный телефон без SIM-карты, постоянно подключённый к зарядке и Wi-Fi роутера.

**Перспектива (идея создателя, пока не реализована):** доработать программу до **унификации под разные модели роутеров**, чтобы в будущем **продавать её как услугу родителям детей** (родительский контроль домашнего интернета по расписанию). Подробнее — в разделе 8.

---

## 2. Как создавался проект

Проект написан за один день — **19 декабря 2026 года** — в паре «автор + ИИ-агент» и прошёл путь от разведки реального веб-интерфейса роутера до публикации на GitHub. Хронология:

1. **Разведка роутера без слепого кодирования.** Автор сформулировал большое ТЗ (промпт 1 в `ProjectPromtsLegend.MD`), открыл страницу входа в браузере, вручную вводил логин/пароль/капчу. Агент изучил HTML/JS/сетевые запросы: `first.asp`, `captcha.asp`, `captcha.bmp`, `POST /goform/formLogin`, `tcpipwan.asp`, `POST /goform/formWanTcpipSetup`, `GET /goform/formReboot`. «Сохранить» и «Перезагрузить» без явного разрешения не нажимались.
2. **Протокол и капча.** Снят точный протокол запросов (зафиксирован в `RouterProtocol.kt` и тестах `RouterProtocolTest`). Собраны 152 реальных примера капчи (8 символов, 29 глифов) и локальный шаблонный распознаватель без облака (`assets/captcha_templates.json`).
3. **MVP.** Нативное приложение Kotlin с двумя кнопками, лампочкой, пошаговым прогрессом, настройками и журналом. Настройка таймаута ожидания перезагрузки (по умолчанию 240 с, диапазон 30–600 с) и интервала опроса (по умолчанию 2 с, 1–10 с).
4. **Первые живые испытания.** Сначала тестировали на **Samsung Galaxy S23+ (SM-S916N, Android 16 / API 36)**. Выявлены и решены проблемы:
   - запросы к роутеру шли не через Wi-Fi, когда интернета в сети нет → привязка сокетов к Wi-Fi через `Network.getSocketFactory()`;
   - ошибка `EPERM` при включённом VPN **Tailscale** → подсказка пользователю отключить VPN;
   - после перезагрузки роутера телефон не возвращался в Wi-Fi → добавлено **Wi-Fi-предложение** (`WifiNetworkSuggestion`) с паролем Wi-Fi из настроек.
5. **Wi-Fi автоподключение.** В настройках появились поле SSID с поиском сетей и ручным вводом, поле пароля Wi-Fi, разрешения на геолокацию; `WifiAutoConnect` регистрирует сеть как рекомендуемую, хранит только SHA-256-отпечаток, `nudgeReconnect()` подталкивает сканирование во время ожидания.
6. **Целевое устройство.** Автор подключил **Galaxy A30 (SM-A305N, Android 11 / API 30)**, включил на нём режим разработчика и отладку по USB. На A30 и S23+ прошли живые циклы «Выключить»/«Включить».
7. **Важная находка по Wi-Fi.** Если в Android уже сохранён старый ручной профиль сети роутера, One UI может пытаться подключиться к нему с ассоциацией-отказом и игнорировать предложение приложения. После **«Забыть сеть»** и удаления старых профилей авто-подключение через предложение приложения стабильно работает и на A30, и на S23+.
8. **Дополнение (промпт 13).** Реализованы:
   - отказ от показа устаревшего статуса: пока состояние уточняется/идёт операция, показывается только факт («Проверка состояния…», «Статус уточняется…»), старые «Интернет подключён/отключён» не показываются;
   - расписание с ежедневными действиями 06:00 / 22:00, кнопками «+»/«−», режимами «ежедневно», «по дням недели», «каждые N минут» (бесконечно), «один раз»;
   - плановая операция идёт тем же сценарием в foreground-службе; будильники точные (`AlarmManager`), пересоздаются после перезагрузки/смены времени/обновления;
   - тестирование проводится сначала только на целевом A30, чтобы не тратить время на два телефона.
9. **Публикация (промпт 14).** Созданы `ProjectPromtsLegend.MD` и `AGENTS.md`, копия APK положена в проект и на Google Диск, репозиторий залит на GitHub как **HomeRouterWatchDog**.

---

## 3. Что сделано (текущее состояние)

### Функциональность приложения

- **Главный экран** (`MainActivity`):
  - заголовок «Интернет», кнопка «Настройки»;
  - карточка состояния: лампа (цвет), `tvStatusTitle`, `tvStatusDetail`, кнопка «Обновить»;
  - кнопки «Включить интернет» / «Выключить интернет» с диалогом подтверждения («Отмена» / «Продолжить»);
  - ход ручной операции (6 шагов, прогресс-бар, текст текущего шага);
  - итог последней операции (`tvLastResult`, зелёный/красный);
  - карточка **«Расписание»**: список действий (описание, периодичность, время следующего запуска), кнопка **«+»** (диалог добавления), кнопка **«−»** у каждого действия (удаление), подсказка и кнопка выдачи разрешений (точные будильники / экономия батареи);
  - журнал операций (`tvLog`, прокрутка, кнопка «Очистить»);
  - адрес роутера внизу.
- **Честный статус.** `refreshStatus()` сразу сбрасывает старый `status` и показывает «Проверка состояния…». Пока идёт ручная или плановая операция — «Статус уточняется…» без старого статуса. После ошибки/завершения статус запрашивается заново. Статус берётся из `first.asp` по фактическим полям `wan_connection`, `mode`, `wan_ip`.
- **Ручная операция** (`InternetSwitchUseCase`, 6 шагов):
  1. проверка связи с роутером (`first.asp`);
  2. вход в веб-интерфейс (капча распознаётся локально, до 3 попыток);
  3. сохранение режима WAN: включение → `autoIp` (DHCP), выключение → `fixedIp` (статический IP);
  4. перезагрузка роутера;
  5. ожидание целевого состояния (`first.asp` опрашивается до `rebootTimeoutSec`, по умолчанию 240 с); во время ожидания вызываются `wifiAutoConnect.nudgeReconnect()` и `binder.rebindToCurrentWifi()`;
  6. итоговая проверка и запись результата.
- **Настройки** (`SettingsActivity`):
  - адрес роутера, логин, пароль роутера (маскированный ввод с глазом);
  - SSID Wi-Fi (выпадающий список найденных сетей + ручной ввод), кнопка «Найти сети Wi-Fi», пароль Wi-Fi (маскированный);
  - таймаут ожидания перезагрузки (30–600 с), интервал опроса (1–10 с);
  - валидация URL/полей/параметров Wi-Fi; при сохранении вызывается `WifiAutoConnect.sync(...)`.
- **Wi-Fi автоподключение** (`WifiAutoConnect`):
  - `WifiNetworkSuggestion` с WPA2-паролем, на Android 11+ `setIsInitialAutojoinEnabled(true)` и `setCredentialSharedWithUser(true)`;
  - отпечаток SSID+пароля (SHA-256) в `wifi_auto_connect`, чтобы не пересоздавать предложение без нужды;
  - `ensureRegistered()` вызывается в `App.onCreate()` и в начале каждой операции;
  - `nudgeReconnect()`: `startScan()` не чаще раза в 8 с, только при выданном `ACCESS_FINE_LOCATION` и включённой геолокации; ошибки сканирования подавляются.
- **Расписание** (`schedule/*`):
  - при первом запуске создаются два действия: `06:00 · Включить интернет` и `22:00 · Выключить интернет` (ежедневно);
  - режимы: `DAILY` (ежедневно), `WEEKLY` (по выбранным дням недели), `INTERVAL` (каждые N минут, N от 5 до 43 200, повтор бесконечно от времени отсчёта), `ONCE` (один раз в ближайшее указанное время);
  - хранение — JSON в `SharedPreferences("router_schedule")`;
  - будильники — `AlarmManager.setExactAndAllowWhileIdle` при наличии разрешения, иначе `setAndAllowWhileIdle`; `PendingIntent` уникален для каждого id (requestCode + data URI);
  - `ScheduleAlarmReceiver` запускает `ScheduledOperationService` (foreground, тип `dataSync`, канал уведомлений «Действия по расписанию», важность LOW);
  - служба выполняет действие тем же `InternetSwitchUseCase`, пишет в журнал «Расписание: запуск…», «Расписание: готово…» / «Расписание: ошибка…»; `ONCE` удаляется после запуска, остальные перепланируются даже при ошибке; при отсутствии логина/пароля действие пропускается с записью в журнал;
  - `ScheduleRescheduleReceiver` пересоздаёт будильники после `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`, `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`;
  - `OperationGate` (глобальный `Mutex`) не даёт ручной и плановой операциям выполняться одновременно; `MainViewModel` показывает ход плановой операции и после её завершения сам обновляет статус.
- **Журнал** (`OperationLog`): кольцо на 200 записей, время `HH:mm:ss`; сохраняется в `SharedPreferences("operation_log")` и восстанавливается при старте (`OperationLog.attach` в `App`). Никогда не содержит логинов, паролей, cookie и тел запросов.
- **Хранилище настроек** (`AppSettings`, `SecretStore`): `router_settings` (URL, SSID, таймауты), `router_secrets` (логин, пароль роутера, пароль Wi-Fi). Резервное копирование приложения отключено (`android:allowBackup="false"`).
- **Разрешения** (`AndroidManifest.xml`): `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `RECEIVE_BOOT_COMPLETED`, `SCHEDULE_EXACT_ALARM`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.

### Тесты и проверки

- **20 JVM-тестов**, все проходят:
  - `CaptchaSolverTest` — 4 теста: точное распознавание всех **152** сохранённых примеров капчи, распознавание свежего живого примера (`live.argb.gz`), корректный отказ на пустом изображении и неверных размерах;
  - `RouterProtocolTest` — 8 тестов: разбор полей формы входа, `first.asp`, токена капчи, точное совпадение тела `formWanTcpipSetup` со снятым с роутера;
  - `ScheduleTimeTest` — 8 тестов: ежедневные, недельные, интервальные и разовые запуски, расчёт точки отсчёта, подписи, сериализация/десериализация хранилища.
- **Живые проверки на роутере:**
  - S23+ после удаления старого сохранённого профиля Wi-Fi роутера: «Выключить» 18:38:50–18:40:24 (Wi-Fi поднялся сам, роутер перешёл в `STATIC`), «Включить» 18:40:47–18:42:24 (Wi-Fi поднялся сам, `DHCP`, интернет вернулся);
  - A30, у которого удалены все сохранённые профили сети роутера и оставлено только предложение приложения: «Выключить» 18:51:47–18:53:25, «Включить» 18:53:49–18:55:26 — оба цикла завершились штатно, Wi-Fi поднялся автоматически;
  - проверка после внедрения расписания: 2 точных будильника (22:00 и 06:00); полная фоновая цепочка «будильник → receiver → foreground-служба → операция → журнал → перепланирование» проверена на A30 с временно подставленным недоступным адресом роутера `http://127.0.0.1:9` (реальный роутер не трогали); настройки и расписание восстановлены;
  - на момент завершения разработки интернет **включён** (`DHCP`), оба телефона подключены к Wi-Fi роутера, `ping 8.8.8.8` проходит.
- **Известные ограничения и нюансы:**
  - A30 на момент последней проверки был под графическим ключом, поэтому нажатия «+»/«−» пальцем через UI не прокликивались; создание экранов и диалога проверено через запуск без ошибок, логика добавления/удаления/расчёта — тестами;
  - после добавления расписания живые циклы на реальном роутере не повторялись (чтобы не отключать домашний интернет);
  - на S23+ (One UI / Android 16) старый сохранённый профиль Wi-Fi может мешать автоподключению по предложению — помогает «Забыть сеть» для сети роутера (сделать один раз);
  - на Android 12+ для точного запуска нужно разрешение «Точные будильники»; на A30 (Android 11) оно не требуется, но желательно отключить экономию батареи;
  - foreground-служба, запущенная из фона, по ограничениям Android не имеет доступа к location во время работы, поэтому `startScan()` в `nudgeReconnect()` при плановом запуске может не сработать (исключение подавляется); автоподключение при этом опирается на штатное сканирование системы и `WifiNetworkSuggestion`;
  - сборка — **debug APK** (не подписан релизным ключом); для раздачи вовне нужен release-ключ;
  - сессия веб-интерфейса роутера живёт около 10 минут, поэтому вход выполняется заново перед каждой операцией.

---

## 4. Как устроен проект (архитектура ПО)

### Слои и пакеты

```
app/src/main/java/ru/pront/routercontrol/
├── App.kt                       # Application: attach журнала, ensureInitialized расписания, регистрация Wi-Fi
├── MainActivity.kt              # главный экран, рендер состояния, диалоги подтверждения и добавления расписания
├── MainViewModel.kt             # состояние UI (StateFlow), проверка статуса, ручная операция, реакция на плановую
├── SettingsActivity.kt          # настройки, поиск Wi-Fi сетей, валидация, сохранение
├── captcha/
│   ├── CaptchaAssets.kt         # загрузка шаблонов из assets/captcha_templates.json
│   └── CaptchaSolver.kt         # локальное распознавание (без Android API, тестируется на JVM)
├── data/
│   ├── AppSettings.kt           # RouterConfig + SharedPreferences("router_settings")
│   └── SecretStore.kt           # интерфейс SecretStore + SharedPrefsSecretStore("router_secrets")
├── domain/
│   ├── InternetSwitchUseCase.kt # сценарий из 6 шагов (вход → WAN → reboot → ожидание → проверка)
│   ├── OperationGate.kt         # глобальный Mutex + StateFlow текущей плановой операции
│   └── Errors.kt                # toUserMessage(): человекочитаемые ошибки, подсказка про VPN/EPERM
├── log/
│   └── OperationLog.kt          # кольцевой журнал 200 записей + персистентность в SharedPreferences
├── net/
│   ├── RouterClient.kt          # OkHttp-клиент H734GP: fetchStatus, login, saveWanMode, reboot, waitForTarget
│   ├── RouterProtocol.kt        # WanMode, RouterStatus, RouterHtml (парсинг), buildWanSetupBody
│   ├── WifiNetworkBinder.kt     # привязка сокетов к Wi-Fi через Network.getSocketFactory()
│   └── WifiAutoConnect.kt       # WifiNetworkSuggestion, отпечаток, nudgeReconnect
└── schedule/
    ├── ScheduleAction.kt        # модель действия (operation, hour, minute, repeatMode, days, interval, anchor)
    ├── ScheduleTime.kt          # чистые расчёты nextTrigger/prepareAnchor/подписи (JVM-тесты)
    ├── ScheduleStore.kt         # JSON-хранилище действий + значения по умолчанию
    ├── ScheduleManager.kt       # постановка/отмена будильников AlarmManager, проверки разрешений
    ├── ScheduleAlarmReceiver.kt # BroadcastReceiver будильника → запуск foreground-службы
    ├── ScheduleRescheduleReceiver.kt # пересоздание будильников после boot/time/update
    └── ScheduledOperationService.kt  # foreground-служба выполнения планового действия
```

Ресурсы: `res/layout/activity_main.xml`, `activity_settings.xml`, `dialog_schedule_action.xml`, `item_schedule.xml`; `res/values/{colors,strings,themes}.xml`; `res/drawable/{bg_lamp,ic_launcher}.xml`.  
Ассеты: `assets/captcha_templates.json` — 29 глифов (`version=1`, `source=H734GP fw 1.10.01`, алфавит `35$!871b=if%d#hq^4@mr26yn9ja+`).  
Тесты: `app/src/test/java/.../{captcha/CaptchaSolverTest,net/RouterProtocolTest,schedule/ScheduleTimeTest}.kt`; ресурсы капчи — `app/src/test/resources/captcha/cap*.argb.gz`, `expected.txt`, `live.argb.gz`.

### Поток данных и управление состоянием

- `MainViewModel` — `AndroidViewModel`; `_state: MutableStateFlow<MainUiState>` объединяется через `combine` с `OperationLog.lines` и `OperationGate.scheduledOperation`; UI собирает `uiState` в `repeatOnLifecycle(STARTED)`.
- `MainUiState`: `status: RouterStatus?`, `statusChecking`, `statusError`, `operation: OperationUi?`, `scheduledRunning: Boolean?`, `lastResult`, `lastResultOk`, `logs`.
- Ручная операция не запускается, если `operationJob` активен или `OperationGate.scheduledOperation != null`; `refreshStatus()` не идёт во время ручной/плановой операции; `combine` подписан на `OperationGate`, поэтому запуск плановой операции сразу меняет UI (сбрасывает статус, показывает «Статус уточняется…», блокирует кнопки), а по завершении вызывает `refreshStatus()`.
- `WifiNetworkBinder.withWifi { ... }` привязывает процесс к текущей Wi-Fi-сети и восстанавливает привязку в `finally`; `WifiBoundSocketFactory` для каждого нового сокета берёт `ConnectivityManager.allNetworks`, отфильтровывает `TRANSPORT_WIFI`, предпочитает сеть с `NET_CAPABILITY_INTERNET`, и создаёт сокет через `network.socketFactory`. Это позволяет ходить на `192.168.35.1`, даже когда интернета в Wi-Fi нет и система считает Wi-Fi «без интернета».

### Протокол роутера (H734GP, прошивка 1.10.01)

- Страницы в кодировке EUC-KR; сессия ~10 минут; вход выполняется перед каждой операцией.
- **`GET /first.asp`** (без авторизации): `var wan_connection = N;`, `<input name="mode" value="...">`, `<input name="wan_ip" value="...">`. `isOnline = wanConnection != 0`; `isDhcp` — `mode` содержит `dhcp`/`auto`. Используется для статуса и ожидания цели.
- **Вход:** `GET /first.asp` → поля формы `formLogin` (скрытые/readonly поля, кроме `id/passwd/captcha_code/enc_*`) → `GET /captcha.asp` (токен `captcha_token`, fallback — 20 hex-символов) → `GET /captcha/captcha.bmp?dummy=<время>` → локальное распознавание → `POST /goform/formLogin` (`application/x-www-form-urlencoded`): базовые поля + `link_status`, `enc_id`, `enc_pwd`, `enc_captcha_code` (кодируются функцией `btoa` в клиенте) и `captcha_token`. Успех — `302` с `Location`, содержащим `home.asp`. До 3 попыток, пауза 400 мс; cookie `loginBlockedRemain` превращается в понятное сообщение о блокировке.
- **WAN:** `GET /tcpipwan.asp` (проверка наличия `formWanTcpipSetup`) → `POST /goform/formWanTcpipSetup` с телом `buildWanSetupBody(target)`: `wanType=autoIp|fixedIp`, `hostName=H734GP/NAT/NA`, `wan_ip=172.2.1.1`, `wan_mask=255.255.255.0`, `wan_gateway=172.2.1.254`, `jumboMtuSize=9000`, `dhcpMtuSize=1500`, `fixedIpMtuSize=1500`, `dnsMode=dnsManual`, `dns2=`, `cmd=save_only`, `submit-url=/tcpipwan.asp`, `save_only` = EUC-KR «저장» (`%C0%FA%C0%E5`). Успех — `302` на `tcpipwan.asp`. Изменения применяются только после перезагрузки.
- **Перезагрузка:** `GET /goform/formReboot` с `Referer: /reboot.html`; обрыв соединения считается ожидаемым. `callTimeout` 8 с, `statusClient` 6 с, обычный `readTimeout` 15 с, `connectTimeout` 5 с.
- **Ожидание цели** (`waitForTarget`): `DHCP` — `isOnline && isDhcp`; `STATIC` — `!isOnline && !isDhcp`. Цикл: `rebindWifi()` → `fetchStatus()` → проверка цели → `onWait(elapsed, lastStatus)` → `delay(min(pollMs, remaining))`. По истечении таймаута — `RouterException` с последним известным состоянием или причиной недоступности.
- **Капча:** 8 символов, алфавит из 29 глифов (цифры, строчные латинские буквы, спецсимволы), рендер без искажений. `CaptchaSolver`: бинаризация (`alpha > 100` и среднее RGB `< 128`), сегментация по столбцам с чернилами, точное совпадение сигнатуры (размер + строки битовой маски) с эталоном, иначе IoU-сравнение с эталонами со сдвигами ±1 px (порог 0.80, отрыв от второго места ≥ 0.05). Всё локально, без сети и Android API.

### Расписание: модель и жизненный цикл

- `ScheduleAction(id, operation[ENABLE|DISABLE], hour, minute, repeatMode[DAILY|WEEKLY|INTERVAL|ONCE], daysOfWeek(1=Пн..7=Вс), intervalMinutes, anchorMillis)`.
- `ScheduleTime.nextTrigger(afterMillis, action, zone)`:
  - `DAILY` — ближайшие `hour:minute` строго после `afterMillis` (сегодня или завтра);
  - `WEEKLY` — ближайший выбранный день недели (если дни пусты — `null`);
  - `INTERVAL` — `anchor + k*interval` строго после `afterMillis`; `anchor` для нового действия = сегодняшние `hour:minute` (может быть в прошлом); интервал ограничен 5..43 200 минутами;
  - `ONCE` — `anchorMillis`, если он ещё в будущем; для нового действия `prepareAnchor` ставит ближайшее `hour:minute` (сегодня или завтра). После выполнения `ONCE` удаляется из хранилища.
- `ScheduleManager`:
  - `ensureInitialized(ctx)`: `ensureDefaults()` + `rescheduleAll()`;
  - `add(ctx, draft)`: `prepareAnchor` → `ScheduleStore.add` → постановка будильника;
  - `remove(ctx, id)`: удаление из хранилища + отмена `PendingIntent`;
  - `rescheduleAll(ctx)`: для каждого действия — `scheduleAt(next)` или `cancel`; вызывается после каждого выполнения повторяющегося действия, при старте приложения, в `onResume` главного экрана и из `ScheduleRescheduleReceiver`;
  - `canScheduleExactAlarms()` (Android 12+), `isIgnoringBatteryOptimizations()` — используются для подсказок и кнопки «Разрешить работу в фоне».
- `ScheduledOperationService`: `onStartCommand` проверяет действие в хранилище, вызывает `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)` с низкоприоритетным уведомлением, в `Dispatchers.IO` берёт `OperationGate.mutex.withLock`, выполняет `InternetSwitchUseCase` и обновляет уведомление текстом шага; в `finally` — `stopForeground(STOP_FOREGROUND_REMOVE)`/`stopSelf`, удаление `ONCE` или `rescheduleAll()`.
- **Хранилища SharedPreferences:** `router_settings` (`base_url`, `wifi_ssid`, `reboot_timeout_sec`, `poll_interval_ms`, `connect_timeout_sec`, `read_timeout_sec`), `router_secrets` (`username`, `password`, `wifi_password`), `wifi_auto_connect` (`suggestion_fingerprint`), `router_schedule` (`actions_json`), `operation_log` (`entries_json`).

### Безопасность и секреты

- Логин, пароль роутера и пароль Wi-Fi **не хранятся в коде, не логируются, не коммитятся**. Они вводятся пользователем в настройках и лежат в `SharedPreferences` приложения (`SecretStore`); бэкап отключён. Интерфейс `SecretStore` позволяет позже заменить реализацию на `EncryptedSharedPreferences`/Android Keystore без изменения остального кода.
- Журнал операций (`OperationLog`) и уведомления службы не содержат секретов, cookie и тел запросов.
- При отладке через `adb` нельзя печатать в вывод содержимое `shared_prefs/router_secrets.xml`; проверять только длины/булевы признаки.
- Временные файлы (дампы Wi-Fi профилей, XML интерфейса, логи испытаний) удаляются; экспортированные XML Wi-Fi профилей с паролем удалять немедленно.
- `local.properties` (путь к Android SDK) — машинно-зависимый, в Git не входит (`.gitignore`).

### Сборка, тесты, артефакты

- Стек: Kotlin 1.9.24, Android Gradle Plugin 8.5.2, Gradle 8.7, JDK 17, `compileSdk = 34`, `minSdk = 26` (Android 8.0+), `targetSdk = 34`. ViewBinding. Зависимости: `androidx.core:core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `constraintlayout:2.1.4`, `lifecycle-runtime-ktx`/`lifecycle-viewmodel-ktx:2.8.3`, `activity-ktx:1.9.0`, `kotlinx-coroutines-android:1.8.1`, `okhttp:4.12.0`; тесты — `junit:4.13.2`, `org.json:json:20231013`.
- Восстановление секретов из Google Диска в рабочую копию на VPS (в Git не попадают):
  ```bash
  mkdir -p /root/.secrets/HomeRouterWatchDog
  chmod 700 /root/.secrets/HomeRouterWatchDog
  rclone copy gdrive:!projects/Github/HomeRouterWatchDog/secrets/ /root/.secrets/HomeRouterWatchDog/
  chmod 600 /root/.secrets/HomeRouterWatchDog/*
  ```
- Актуальная сборка и тесты на VPS (JDK 17, Android SDK `/opt/android-sdk`):
  ```bash
  set -a
  . /root/.secrets/HomeRouterWatchDog/release.env
  . /root/.secrets/HomeRouterWatchDog/debug.env
  set +a
  cd /tmp/opencode/HomeRouterWatchDog
  JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk \
    ./gradlew clean testDebugUnitTest testReleaseUnitTest assembleRelease assembleDebug --console=plain
  ```
  Тесты: debug — 34 (включая `DebugConfigTest` из `src/testDebug`), release — 32 (общие JVM-тесты из `src/test`). При переносе исходников между source sets/ресурсами при необходимости помогает `clean`.
- Результаты: `app/build/outputs/apk/release/app-release.apk` (release, `ru.pront.routercontrol`, `2.2.1`) и `app/build/outputs/apk/debug/app-debug.apk` (debug, `ru.pront.routercontrol.debug`, `2.2.1-debug`).
- **Публикация:** только в `gdrive:!projects/Github/HomeRouterWatchDog/`:
  - `HomeRouterWatchDog-2.2.1.apk` — release;
  - `HomeRouterWatchDog-2.2.1-debug.apk` — debug.
  Старые APK из папки проекта на Диске удалять. В `~/storage/shared/Download/HomeRouterWatchDog/` на телефоне APK не складывать.
- Проверка перед публикацией (`BT=/opt/android-sdk/build-tools/34.0.0`):
  - `$BT/aapt2 dump badging ... | grep -E '^package:|^application-label:'` — package/version/label и `minSdk 26`/`targetSdk 34`;
  - `$BT/apksigner verify --print-certs ...` — подпись release ключом `hrwd-release` (`C5:0D:0A:...:45:E2`), debug — ключом `hrwd-debug` (`AE:8E:97:...:11:D7`);
  - `aapt2 dump xmltree ... --file AndroidManifest.xml` — в release `SettingsActivity` не экспортирована, нет `DiagInitProvider`/`DebugDumpReceiver`; в debug они есть;
  - содержимое `classes*.dex` release не содержит `DEFAULT_PROBE`, endpoint `100.106.101.104`, токена, `DebugConfig`/`DiagInitProvider`/`DebugDumpReceiver`-подобных debug-классов и строки «Отладочный режим»; готовый цикл проверки — в `README.md`, раздел «Проверка APK перед публикацией».
- Секреты: централизованно `gdrive:!projects/Github/HomeRouterWatchDog/secrets/` (`release.keystore`, `release.env`, `release.keystore.base64`, `debug.keystore`, `debug.env`, `debug.keystore.base64`, `backend.env`, `probe-token.txt`, `README.txt`); рабочая копия `/root/.secrets/HomeRouterWatchDog/`.
- Исторический Windows-скрипт `scripts/build.ps1` оставлен для локальной сборки на рабочей станции автора.
- Отладочный бэкенд по требованию владельца удалён с VPS (`hrwd-probe.service` удалён, `/root/hrwd` удалён); исходники и инструкция повторного развёртывания — `debug-backend/README.md`.

---

## 5. Железо и инфраструктура

### Целевое устройство (эксплуатация)

- **Samsung Galaxy A30, модель SM-A305N** (корейская версия), Android 11 (API 30), без SIM-карты, постоянно на зарядке, подключён к Wi-Fi 2.4 ГГц роутера; экран обычно выключен, приложение работает в фоне по расписанию.
- Установлены и настроены: разрешение на геолокацию (для поиска Wi-Fi и подталкивания сканирования), предложение Wi-Fi роутера одобрено пользователем, отключена экономия батареи (рекомендуется), при необходимости — точные будильники.

### Тестовое устройство

- **Samsung Galaxy S23+ (SM-S916N)**, Android 16 (API 36), One UI; использовался для первых живых циклов и отладки. Для стабильного автоподключения по предложению приложения на нём нужно удалить старый сохранённый профиль сети роутера («Забыть сеть»).

### Роутер и сеть

- **SK Broadband H734GP**, прошивка **1.10.01**, веб-интерфейс `http://192.168.35.1` (HTTP, EUC-KR, встроенный веб-сервер `webs/2.5.0`, HTTP/1.0). Управление интернетом — переключение WAN между `autoIp` и `fixedIp` с перезагрузкой.
- Wi-Fi 2.4 ГГц роутера; имя сети (SSID) и пароль Wi-Fi вводятся пользователем в настройках приложения и в репозитории не публикуются.
- Перезагрузка роутера занимает ~1–2 минуты; после неё Wi-Fi и веб-интерфейс доступны сразу, интернет появляется при `autoIp`.
- **Tailscale VPN** на телефоне мешает привязке сокетов к Wi-Fi роутера (ошибка `EPERM` / `Operation not permitted`) — на время работы приложения VPN должен быть выключен; приложение выводит понятную подсказку.

### Рабочая станция и инструменты

- Windows-ноутбук; проект в `C:\Users\pront\OneDrive\Documents\Проект по умолчанию` (путь с кириллицей и OneDrive).
- Android SDK/инструменты в `C:\Users\pront\AppData\Local\AndroidDev`: JDK 17, Gradle 8.7, `platform-tools\adb.exe`; сборка идёт во внешнюю папку `...\AndroidDev\work\build`.
- Отладка и живые испытания — через `adb` (UI Automator, `uiautomator dump`, `input tap`, `cmd wifi`, `dumpsys`, `logcat`). Для испытаний использовались вспомогательные временные скрипты и логи в `%TEMP%\opencode` (после проверок удалены).
- Исходники и APK сохраняются в GitHub и на Google Диске; секреты (токены) в репозиторий не входят.

---

## 6. Правила для ИИ-агентов и разработчиков

1. **Читать `ProjectPromtsLegend.MD`** — там дословные требования автора; при противоречиях ориентироваться на последние промпты и явные указания пользователя.
2. **Никогда не выводить и не коммитить секреты**: логин/пароль роутера, пароль Wi-Fi, cookie сессий, токены. Не выполнять `cat shared_prefs/router_secrets.xml` и аналогичное; проверять только длины/флаги. Экспортированные XML Wi-Fi профилей с паролем удалять сразу.
3. **Не запускать живые операции «Выключить/Включить» и реальные плановые действия на роутере без явного разрешения пользователя** — это отключает домашний интернет всей семье (дети играют онлайн). Сначала тесты и симуляции.
4. **Тестировать сначала на целевом A30**; на S23+ и второй телефон ставить только после того, как всё отлажено (прямое указание из промпта 13).
5. Для проверки расписания без влияния на роутер использовать временную подмену `base_url` на недоступный адрес (`http://127.0.0.1:9`) через `run-as`/бэкап `shared_prefs`, обязательно делать `am force-stop` перед восстановлением файлов (SharedPreferences кэшируются в памяти процесса) и возвращать исходные настройки/расписание/журнал.
6. **Не трогать посторонние файлы** в рабочей папке (например, `CU_Travel_*.md` — не относится к проекту; не коммитить и не удалять).
7. Сохранять русскоязычный интерфейс, стиль Material 3, существующие паттерны (ViewBinding, StateFlow, ViewModel, `OperationLog`, `OperationGate`).
8. После изменений: сборка на VPS (`clean testDebugUnitTest testReleaseUnitTest assembleRelease assembleDebug`) должна завершаться `BUILD SUCCESSFUL`, все тесты — проходить (34 debug / 32 release); при изменении поведения обновлять `AGENTS.md`/`README.md`/`docs/HANDOVER.md`, а готовые APK публиковать только в `gdrive:!projects/Github/HomeRouterWatchDog/`, удаляя устаревшие файлы оттуда (не в телефонные загрузки).
9. Не хардкодить учётные данные, адреса и пароли; всё пользовательское — в настройках. Не логировать чувствительные данные.
10. Помнить об ограничениях Android: foreground-service `dataSync`, точные будильники (Android 12+), оптимизация батареи, доступ к location из фоновой foreground-службы, ограничения сканирования Wi-Fi.

---

## 7. Карта репозитория

```
HomeRouterWatchDog/
├── AGENTS.md                       # этот файл
├── ProjectPromtsLegend.MD          # дословная история промптов автора
├── README.md                       # краткое описание для GitHub
├── .github/workflows/android.yml   # CI: тесты, debug и подписанный release
├── build.gradle.kts, settings.gradle.kts, gradle.properties
├── scripts/build.ps1               # историческая сборка на Windows
├── debug-backend/                  # исходники и инструкция отладочного бэкенда (сейчас не развёрнут)
├── docs/HANDOVER.md                # сводка требований и решений
├── sessions/
│   ├── README.md                   # как импортировать сессию и что вычищено
│   └── HomeRouterWatchDog-session.json # экспорт сессии OpenCode
└── app/
    ├── build.gradle.kts            # версии, подписи, DebugConfig-дефолты
    └── src/
        ├── main/                   # общий код (без отладочного пакета и токенов)
        ├── debug/                  # debug-пакет, DiagHooks, скрытый диалог, панель, манифест
        ├── release/                # no-op DiagHooks для чистого release
        ├── testDebug/              # JVM-тесты отладочного конфига
        └── test/                   # JVM-тесты капчи, протокола, расписания
```

---

## 8. Перспектива развития (идея создателя)

Создатель подумывает, что в будущем программа может быть доработана до **унификации под разные роутеры**, чтобы **продавать её как услугу родителям детей**. Сейчас это только замысел; в коде заложены точки расширения, но поддержки других моделей нет.

Возможные направления (не реализовано):

- **Абстракция протокола роутера.** Выделить интерфейс драйвера (например, `RouterDriver`: `fetchStatus`, `login`, `setInternetEnabled`, `reboot`, `waitForTarget`) и набор реализаций под вендоров/модели; `InternetSwitchUseCase` и расписание уже не зависят от HTML-деталей H734GP, кроме `RouterClient`/`RouterHtml`/`buildWanSetupBody`.
- **Определение модели и автоподбор драйвера** по ответу веб-интерфейса (заголовки, HTML, поля формы) с ручным выбором в настройках как fallback.
- **Пакеты капч и распознавателей** для разных роутеров (шаблоны глифов, при необходимости — лёгкий локальный OCR); капча H734GP остаётся частным случаем.
- **Разные способы отключения интернета**: переключение WAN-режима, отключение WAN-соединения, блокировка по MAC/расписанию, родительский контроль, API/CLI у продвинутых моделей.
- **Продукт для родителей**: простой мастер первой настройки, расписание (время, дни недели, праздники/каникулы, лимиты экранного времени), удалённое управление и уведомления, несколько детей/устройств, подписка/аренда настроенного телефона-шлюза, личный кабинет.
- **Инфраструктура**: release-подпись и Play Store/распространение APK, CI-сборка, шифрование секретов через Android Keystore, тесты на матрице устройств и роутеров, документация для пользователей.

При развитии в этом направлении важно сохранить ключевые принципы: работа без облака для базового сценария, локальное распознавание капчи, безопасное хранение секретов и обязательное подтверждение/осознанность при отключении домашнего интернета.
