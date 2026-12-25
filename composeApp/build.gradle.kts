import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    kotlin("plugin.compose")
    id("com.android.application")
    id("org.jetbrains.compose")
}

val appVersion = "2.0.0"

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":shared"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.ui)
                implementation("io.insert-koin:koin-core:4.2.2")
                implementation("io.insert-koin:koin-compose:4.2.2")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                implementation("io.ktor:ktor-client-core:3.3.0")
            }
        }
        val androidMain by getting {
            dependencies {
                implementation("androidx.activity:activity-compose:1.9.3")
                implementation("androidx.camera:camera-core:1.4.2")
                implementation("androidx.camera:camera-camera2:1.4.2")
                implementation("androidx.camera:camera-lifecycle:1.4.2")
                implementation("androidx.camera:camera-view:1.4.2")
                implementation("androidx.exifinterface:exifinterface:1.3.6")
                implementation("androidx.media3:media3-exoplayer:1.4.1")
                implementation("androidx.media3:media3-ui:1.4.1")
                implementation("androidx.core:core-ktx:1.15.0")
                implementation("androidx.webkit:webkit:1.12.1")
                implementation("androidx.security:security-crypto:1.1.0-alpha06")
                implementation("com.google.zxing:core:3.5.3")
                implementation("io.ktor:ktor-client-okhttp:3.3.0")
                implementation("app.cash.sqldelight:android-driver:2.1.0")
                implementation("com.google.firebase:firebase-messaging:24.1.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation("io.github.kevinnzou:compose-webview-multiplatform:2.0.3")
                implementation("io.ktor:ktor-client-java:3.3.0")
                implementation("com.google.zxing:core:3.5.3")
                implementation("app.cash.sqldelight:sqlite-driver:2.1.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

android {
    namespace = "chat.convert.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "chat.convert.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 20000
        versionName = appVersion
        val defaultApiUrl = System.getenv("CONVERT_API_URL") ?: "http://10.0.2.2:8080"
        val directoryUrls = System.getenv("CONVERT_DIRECTORY_URLS") ?: ""
        buildConfigField("String", "DEFAULT_API_URL", "\"$defaultApiUrl\"")
        buildConfigField("String", "DEFAULT_DIRECTORY_URLS", "\"$directoryUrls\"")
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
}

compose.desktop {
    application {
        mainClass = "chat.convert.app.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            // The Compose plugin's default module heuristic misses modules used reflectively by Ktor
            // (java.net.http), JDBC/SQLite/WebView helpers. Without them the packaged app dies at
            // startup with NoClassDefFoundError / "Java Exception" even though `gradle run` works.
            includeAllModules = true
            packageName = "Convert"
            packageVersion = appVersion
            description = "Convert Messenger for Windows"
            vendor = "Convert"
            windows {
                menuGroup = "Convert"
                shortcut = true
                dirChooser = true
                // Always a GUI-subsystem launcher: no console window should appear on Windows.
                console = false
                perUserInstall = true
                upgradeUuid = "7d6f9b1e-3a4c-4f6e-9b1d-2c8a5e4f7a10"
            }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

// KCEF (desktop WebView used for LiveKit calls) pulls JOGL/GlueGen 2.5.0 from jogamp.org.
// 2.6.0 is available on Maven Central (including native classifiers), which keeps builds reproducible in CI.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jogamp.gluegen" || requested.group == "org.jogamp.jogl") {
            useVersion("2.6.0")
        }
    }
}

// Optional FCM: drop composeApp/google-services.json and the plugin is applied automatically.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}
