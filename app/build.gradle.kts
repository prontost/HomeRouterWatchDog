// Модуль приложения. Здесь собраны:
// - Android-настройки (SDK, ViewBinding, BuildConfig);
// - зависимости (Room, DataStore, OkHttp, AndroidX);
// - release-подпись из переменных окружения (ключ в Git не попадает).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

// Значения отладочного бэкенда по умолчанию зашиваются в BuildConfig, чтобы владельцу не
// приходилось вводить адрес/токен вручную в скрытом диалоге настроек. При этом их всё ещё
// можно переопределить в этом диалоге (runtime, без пересборки) при переносе бэкенда.
//
// Откуда берутся значения по умолчанию (по убыванию приоритета):
// 1. Gradle-свойства `-PhrwdDefaultEndpoint=...` и `-PhrwdDefaultToken=...`;
// 2. переменные окружения `HRWD_DEFAULT_ENDPOINT` и `HRWD_DEFAULT_TOKEN`;
// 3. локальные секреты из Google Drive: `/root/.secrets/HomeRouterWatchDog/backend.env`
//    (HRWD_DEFAULT_ENDPOINT/HRWD_DEFAULT_TOKEN) либо `/root/hrwd/runtime.env` + `/root/hrwd/token`.
// Токен в Git не попадает: он читается из файла секретов во время сборки.
fun parseHrwdEnv(file: File): Map<String, String> {
    if (!file.isFile) return emptyMap()
    return file.readLines(Charsets.UTF_8)
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
        .associate { line ->
            val idx = line.indexOf('=')
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }
}

fun firstNonBlank(vararg values: String?): String =
    values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

fun asBuildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val localSecretsDir = File(System.getenv("HRWD_SECRETS_DIR") ?: "/root/.secrets/HomeRouterWatchDog")
val backendEnv = parseHrwdEnv(File(localSecretsDir, "backend.env"))
val hrwdRuntime = parseHrwdEnv(File("/root/hrwd/runtime.env"))
val hrwdVpsToken = runCatching {
    File("/root/hrwd/token").takeIf { it.isFile }?.readText(Charsets.UTF_8)
}.getOrNull() ?: runCatching {
    File(localSecretsDir, "probe-token.txt").takeIf { it.isFile }?.readText(Charsets.UTF_8)
}.getOrNull()
val defaultProbeEndpoint: String = firstNonBlank(
    findProperty("hrwdDefaultEndpoint") as String?,
    System.getenv("HRWD_DEFAULT_ENDPOINT"),
    backendEnv["HRWD_DEFAULT_ENDPOINT"],
    System.getenv("HRWD_BIND")?.let { host ->
        "http://$host:${System.getenv("HRWD_PORT") ?: hrwdRuntime["HRWD_PORT"] ?: "8787"}"
    },
    hrwdRuntime["HRWD_BIND"]?.let { host ->
        "http://$host:${hrwdRuntime["HRWD_PORT"] ?: "8787"}"
    },
)
val defaultProbeToken: String = firstNonBlank(
    findProperty("hrwdDefaultToken") as String?,
    System.getenv("HRWD_DEFAULT_TOKEN"),
    backendEnv["HRWD_DEFAULT_TOKEN"],
    hrwdVpsToken,
)

// Параметры release-подписи берутся только из окружения: секреты не коммитятся.
// Если переменных нет, release-сборка остаётся неподписанной (её нельзя установить),
// но debug-сборка и тесты работают всегда.
val releaseKeystoreFile: String? = System.getenv("HRWD_KEYSTORE_FILE")
val releaseKeystorePassword: String? = System.getenv("HRWD_KEYSTORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("HRWD_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("HRWD_KEY_PASSWORD")

// Параметры постоянной debug-подписи: чтобы обновления debug-сборки ставились поверх
// предыдущей без удаления приложения. Если переменных нет — используется обычный debug-ключ AGP.
val debugKeystoreFile: String? = System.getenv("HRWD_DEBUG_KEYSTORE_FILE")
val debugKeystorePassword: String? = System.getenv("HRWD_DEBUG_KEYSTORE_PASSWORD")
val debugKeyAlias: String? = System.getenv("HRWD_DEBUG_KEY_ALIAS")
val debugKeyPassword: String? = System.getenv("HRWD_DEBUG_KEY_PASSWORD")

android {
    namespace = "ru.pront.routercontrol"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.pront.routercontrol"
        minSdk = 26
        targetSdk = 34
        // Версия 2.2.1 — раздельные release (production, без отладки) и debug (с отладкой);
        // добавлен обязательный мастер недостающих разрешений перед первым использованием.
        // versionCode задаётся вручную; автообновление и внутренний контроль версий не внедряются.
        versionCode = 14
        versionName = "2.2.1"
    }

    signingConfigs {
        if (releaseKeystoreFile != null && releaseKeystorePassword != null &&
            releaseKeyAlias != null && releaseKeyPassword != null
        ) {
            create("release") {
                storeFile = file(releaseKeystoreFile)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
        if (debugKeystoreFile != null && debugKeystorePassword != null &&
            debugKeyAlias != null && debugKeyPassword != null
        ) {
            create("debugPersistent") {
                storeFile = file(debugKeystoreFile)
                storePassword = debugKeystorePassword
                keyAlias = debugKeyAlias
                keyPassword = debugKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Только production-код: без debug-пакета, скрытого диалога, симуляции и бэкенда.
            // Если переменные окружения заданы — подписываем; иначе release не ставится,
            // но это явно видно по имени файла app-release-unsigned.apk.
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            // Debug ставится рядом с release как отдельное приложение и сохраняет отладку.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
            // Значения отладочного бэкенда по умолчанию только в debug-сборке.
            buildConfigField("String", "DEFAULT_PROBE_ENDPOINT", asBuildConfigString(defaultProbeEndpoint))
            buildConfigField("String", "DEFAULT_PROBE_TOKEN", asBuildConfigString(defaultProbeToken))
            signingConfig = signingConfigs.findByName("debugPersistent")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    // Базовые AndroidX/Material-зависимости UI.
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.3")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // HTTP-клиент для веб-интерфейса роутера (H734GP-драйвер).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Room: карточки роутеров, расписания, журнал.
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // DataStore: общеприложенческая настройка activeProfileId.
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Тесты на JVM: капча, протокол, расчёт расписания, чистые правила домена.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
