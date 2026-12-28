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
    // 同仓库时一并检查参考插件源码，独立构建主应用时不要求存在示例目录。
    source.setFrom(
        fileTree(layout.projectDirectory) {
            include(
                "*.gradle.kts",
                "app/*.gradle.kts",
                "app/src/**/*.kt",
                "samples/reference-decoder-plugin/*.gradle.kts",
                "samples/reference-decoder-plugin/src/**/*.kt",
            )
        },
    )
}

tasks.withType<Detekt>().configureEach {
    reports {
        sarif.required.set(true)
    }
}
