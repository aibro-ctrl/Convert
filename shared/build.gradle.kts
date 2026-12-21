plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
    id("app.cash.sqldelight")
}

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
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                api("org.jetbrains.kotlinx:kotlinx-datetime:0.6.0")
                api("io.ktor:ktor-client-core:3.3.0")
                api("io.ktor:ktor-client-content-negotiation:3.3.0")
                api("io.ktor:ktor-serialization-kotlinx-json:3.3.0")
                api("io.ktor:ktor-client-websockets:3.3.0")
                api("app.cash.sqldelight:runtime:2.1.0")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
                implementation("io.ktor:ktor-client-mock:3.3.0")
            }
        }
        val androidMain by getting {
            dependencies {
                implementation("io.ktor:ktor-client-okhttp:3.3.0")
                implementation("app.cash.sqldelight:android-driver:2.1.0")
                implementation("com.google.crypto.tink:tink-android:1.15.0")
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation("io.ktor:ktor-client-java:3.3.0")
                implementation("app.cash.sqldelight:sqlite-driver:2.1.0")
                implementation("com.google.crypto.tink:tink:1.15.0")
            }
        }
    }
}

android {
    namespace = "chat.convert.shared"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

sqldelight {
    databases {
        create("ConvertDatabase") {
            packageName.set("chat.convert.shared.db")
            srcDirs.setFrom("src/commonMain/sqldelight")
        }
    }
}
