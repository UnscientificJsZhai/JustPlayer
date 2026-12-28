plugins {
    id("com.android.application") version "9.5.3"
}

/**
 * 在构建目录 `build/reference-keystores/` 按需生成独立测试签名密钥库，绝不入库。
 */
fun ensureReferenceKeystore(
    keystoreFile: File,
    alias: String,
    commonName: String,
    password: String,
) {
    if (keystoreFile.exists()) return
    keystoreFile.parentFile.mkdirs()
    val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
    val process =
        ProcessBuilder(
            keytool,
            "-genkeypair",
            "-keystore",
            keystoreFile.absolutePath,
            "-storetype",
            "PKCS12",
            "-storepass",
            password,
            "-keypass",
            password,
            "-alias",
            alias,
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "365",
            "-dname",
            "CN=$commonName, OU=ReferencePlugin, O=JustPlayer, C=CN",
        ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    if (code != 0) error("生成参考插件测试签名失败（exit=$code）：\n$output")
}

val keyAliasProp = providers.gradleProperty("referencePlugin.keyAlias").orElse("ref-plugin-a").get()
val keyCnProp = providers.gradleProperty("referencePlugin.keyCn").orElse("JustPlayerRefPluginA").get()
val applicationIdProp =
    providers
        .gradleProperty("referencePlugin.applicationId")
        .orElse("com.unscientificjszhai.justplayer.plugin.reference")
        .get()
val displayNameProp =
    providers
        .gradleProperty("referencePlugin.displayName")
        .orElse("JustPlayer 免版税参考插件 (AV1/FLAC)")
        .get()
val maxConcurrentSessionsProp = providers.gradleProperty("referencePlugin.maxConcurrentSessions").orElse("2").get().toInt()
val versionCodeProp = providers.gradleProperty("referencePlugin.versionCode").orElse("1").get().toInt()
val versionNameProp = providers.gradleProperty("referencePlugin.versionName").orElse("1.0.0-ref").get()
val enableNativeProp = providers.gradleProperty("referencePlugin.enableNative").orElse("true").get().toBoolean()
val keystorePass = "justplayer-ref-plugin"
val keystoreFile = layout.buildDirectory.file("reference-keystores/$keyAliasProp.p12").get().asFile

val ensureReferenceKeystoreTask =
    tasks.register("ensureReferencePluginKeystore") {
        mustRunAfter("clean")
        outputs.file(keystoreFile)
        doLast {
            ensureReferenceKeystore(keystoreFile, keyAliasProp, keyCnProp, keystorePass)
        }
    }

tasks.configureEach {
    if (name.startsWith("validateSigning") || name.startsWith("package")) {
        dependsOn(ensureReferenceKeystoreTask)
    }
}

android {
    namespace = "com.unscientificjszhai.justplayer.plugin.reference"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = applicationIdProp
        minSdk = 29
        targetSdk = 37
        versionCode = versionCodeProp
        versionName = versionNameProp
        manifestPlaceholders["pluginDisplayName"] = displayNameProp
        buildConfigField("int", "MAX_CONCURRENT_SESSIONS", "$maxConcurrentSessionsProp")

        val configuredAbis =
            providers
                .gradleProperty("referencePlugin.abiFilters")
                .orNull
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?: setOf("arm64-v8a", "x86_64")
        ndk {
            abiFilters += configuredAbis
        }

        if (enableNativeProp) {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-std=c++17", "-O2")
                    arguments += listOf("-DANDROID_STL=c++_static")
                }
            }
        }
    }

    if (enableNativeProp) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.31.6"
            }
        }
    }

    signingConfigs {
        create("referencePlugin") {
            storeFile = keystoreFile
            storePassword = keystorePass
            keyAlias = keyAliasProp
            keyPassword = keystorePass
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("referencePlugin")
        }
        release {
            signingConfig = signingConfigs.getByName("referencePlugin")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
