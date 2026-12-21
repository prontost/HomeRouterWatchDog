// Корневые настройки Gradle: репозитории плагинов/зависимостей и список модулей.
// Репозитории задаются централизованно (FAIL_ON_PROJECT_REPOS), чтобы модули не тянули
// разные версии из случайных источников.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "RouterControl"
include(":app")
