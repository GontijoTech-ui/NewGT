plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

fun readBuildEnvOrDotEnv(key: String): String {
    val envVal = System.getenv(key)?.trim().orEmpty()
    if (envVal.isNotEmpty()) return envVal
    val dotEnvFile = rootProject.file(".env")
    if (dotEnvFile.exists()) {
        for (rawLine in dotEnvFile.readLines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) continue
            val k = line.substring(0, eqIdx).trim()
            if (k == key) {
                return line.substring(eqIdx + 1).trim()
                    .removeSurrounding("\"")
                    .removeSurrounding("'")
            }
        }
    }
    return ""
}

fun escapeBuildConfigString(value: String): String {
    return value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "")
        .replace("\r", "")
}

android {
    namespace = "com.gtstore"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gtstore"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        buildConfigField(
            "String",
            "GTSTORE_ADMIN_KEY",
            "\"${escapeBuildConfigString(readBuildEnvOrDotEnv("GTSTORE_ADMIN_KEY"))}\""
        )
        buildConfigField(
            "String",
            "GTSTORE_WORKER_URL",
            "\"${escapeBuildConfigString(readBuildEnvOrDotEnv("GTSTORE_WORKER_URL"))}\""
        )
        buildConfigField(
            "String",
            "CF_ACCESS_CLIENT_ID",
            "\"${escapeBuildConfigString(readBuildEnvOrDotEnv("CF_ACCESS_CLIENT_ID"))}\""
        )
        buildConfigField(
            "String",
            "CF_ACCESS_CLIENT_SECRET",
            "\"${escapeBuildConfigString(readBuildEnvOrDotEnv("CF_ACCESS_CLIENT_SECRET"))}\""
        )
        buildConfigField(
            "String",
            "ADMIN_TOTP_SECRET",
            "\"${escapeBuildConfigString(readBuildEnvOrDotEnv("ADMIN_TOTP_SECRET"))}\""
        )
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }

        val releaseStorePath = System.getenv("GTSTORE_RELEASE_STORE_FILE")
        if (!releaseStorePath.isNullOrBlank() && file(releaseStorePath).exists()) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = System.getenv("GTSTORE_RELEASE_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("GTSTORE_RELEASE_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("GTSTORE_RELEASE_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let {
                signingConfig = it
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Agendamento persistente das verificações do agente (intervalo configurado: 10h)
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("org.jsoup:jsoup:1.18.3")

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}
