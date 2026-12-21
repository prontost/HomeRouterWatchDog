// Корневые плагины сборки. Версии объявлены здесь и переиспользуются модулем :app,
// чтобы не рассинхронизировать Kotlin/AGP/KSP между модулями (сейчас модуль один,
// но «конструктор» предполагает рост проекта).
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    // KSP генерирует код Room во время компиляции; версия строго привязана к версии Kotlin.
    id("com.google.devtools.ksp") version "1.9.24-1.0.20" apply false
}
