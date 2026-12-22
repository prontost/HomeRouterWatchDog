// Модуль приложения. Здесь собраны:
// - Android-настройки (SDK, ViewBinding, BuildConfig);
// - зависимости (Room, DataStore, OkHttp, AndroidX);
// - release-подпись из переменных окружения (ключ в Git не попадает);
// - поле BuildConfig.PROBE_ENDPOINT для отладочных зондов.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

// Точка приёма зондов на VPS (Tailscale). По умолчанию пусто — зонды пишутся только в файл.
// Задаётся при сборке: -PprobeEndpoint=http://100.x.x.x:8787/probe
val probeEndpoint: String = (project.findProperty("probeEndpoint") as String?) ?: ""
// Общий секрет debug-бэкенда зондов/команд (передаётся при сборке, в Git не хранится).
val probeToken: String = (project.findProperty("probeToken") as String?) ?: ""

// Параметры release-подписи берутся только из окружения: секреты не коммитятся.
// Если переменных нет, release-сборка остаётся неподписанной (её нельзя установить),
// но debug-сборка и тесты работают всегда.
val releaseKeystoreFile: String? = System.getenv("HRWD_KEYSTORE_FILE")
val releaseKeystorePassword: String? = System.getenv("HRWD_KEYSTORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("HRWD_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("HRWD_KEY_PASSWORD")

android {
    namespace = "ru.pront.routercontrol"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.pront.routercontrol"
        minSdk = 26
        targetSdk = 34
        // Версия 2.0.7 — кнопка-обновление списка Wi-Fi, динамическое добавление сетей 10 с; без локальных файлов.
        versionCode = 9
        versionName = "2.0.7"

        // Поле доступно только в debug-сборке через BuildConfig.DEBUG; адрес зонда
        // подставляется при сборке, чтобы не хранить инфраструктурные адреса в коде.
        buildConfigField("String", "PROBE_ENDPOINT", "\"$probeEndpoint\"")
        buildConfigField("String", "PROBE_TOKEN", "\"$probeToken\"")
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
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Если переменные окружения заданы — подписываем; иначе release не ставится,
            // но это явно видно по имени файла app-release-unsigned.apk.
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            // Debug и release используют один applicationId, чтобы debug-сборка
            // обновляла установленное приложение, а не ставилась рядом.
            isMinifyEnabled = false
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
