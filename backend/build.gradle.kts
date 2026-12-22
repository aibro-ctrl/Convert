plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

val ktorVersion = "3.3.0"

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-cors:$ktorVersion")
    implementation("io.ktor:ktor-server-default-headers:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-server-rate-limit:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-server-forwarded-header:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-client-websockets:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")

    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.postgresql:postgresql:42.7.4")
    implementation("org.flywaydb:flyway-core:11.1.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.1.0")
    implementation("com.auth0:java-jwt:4.4.0")
    implementation(files("libs/zxing-core-3.5.3.jar"))
    implementation("ch.qos.logback:logback-classic:1.5.15")

    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("io.zonky.test:embedded-postgres:2.1.0")
}

application {
    mainClass.set("chat.convert.backend.ApplicationKt")
}

kotlin {
    jvmToolchain(21)
}

sourceSets {
    main {
        resources.srcDir("../supabase/migrations")
        resources.exclude("**/*.md")
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.register<JavaExec>("devServer") {
    group = "application"
    description = "Runs the backend locally with embedded PostgreSQL and fake auth (development only)"
    mainClass.set("chat.convert.backend.DevServer")
    classpath = sourceSets["test"].runtimeClasspath
    dependsOn("testClasses")
    workingDir = projectDir
}

tasks.register<Sync>("installDevDist") {
    group = "application"
    description = "Copies main/test classes and runtime jars for running DevServer on a test host"
    dependsOn("testClasses")
    into(layout.buildDirectory.dir("install/devdist"))
    from(sourceSets["main"].output) { into("classes") }
    from(sourceSets["test"].output) { into("test-classes") }
    from(files(configurations.testRuntimeClasspath).filter { it.isFile && it.name.endsWith(".jar") }) { into("lib") }
}

tasks.register<Copy>("copyMigrations") {
    from("../supabase/migrations")
    into("src/main/resources/db/migration")
}
