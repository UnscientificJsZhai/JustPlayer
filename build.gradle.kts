import io.gitlab.arturbosch.detekt.Detekt

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.detekt)
}

dependencies {
    detektPlugins(libs.detekt.formatting)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(layout.projectDirectory.file("config/detekt/detekt.yml"))
    basePath = layout.projectDirectory.asFile.absolutePath
    // 从根项目扫描 Kotlin 源码和构建脚本，独立于 Android 的 Kotlin 类型解析。
    source.setFrom(
        fileTree(layout.projectDirectory) {
            include("*.gradle.kts", "app/*.gradle.kts", "app/src/**/*.kt")
        },
    )
}

tasks.withType<Detekt>().configureEach {
    reports {
        sarif.required.set(true)
    }
}
