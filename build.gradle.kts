plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose) apply false
}

val appVersionFile = file("desktop/src/main/kotlin/dev/gladix/desktop/core/AppVersion.kt")
val appVersion = Regex("""const val NAME = "([^"]+)"""")
    .find(appVersionFile.readText())
    ?.groupValues?.get(1)
    ?: error("AppVersion.NAME not found in ${appVersionFile.path}")

subprojects {
    group = "dev.gladix"
    version = appVersion
}