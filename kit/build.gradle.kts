import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
    id("com.gradleup.shadow") version "9.6.1"
}

group = "app.couchdog"
version = "1.0-SNAPSHOT"

val ktor = "3.6.1"

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // Calling the connector: OkHttp, for its per-call timeouts and its pinned TLS.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // Checking every answer against schemas/ (JSON Schema 2020-12, formats asserted as scripts/check.py does).
    implementation("com.networknt:json-schema-validator:1.5.9")
    // The fake source (and later the fake Couchdog): a Ktor server, over HTTPS with a certificate of its own.
    implementation("io.ktor:ktor-server-core:$ktor")
    implementation("io.ktor:ktor-server-netty:$ktor")
    implementation("io.ktor:ktor-network-tls-certificates:$ktor")
    implementation("org.slf4j:slf4j-nop:2.0.17")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Runs on Java 21 or later, whatever JDK builds it.
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_21 } }
java { targetCompatibility = JavaVersion.VERSION_21 }

application {
    mainClass = "app.couchdog.conformance.MainKt"
    applicationName = "couchdog-conformance"
}

// The kit checks against the repository's own schemas, and its tests read the repository's own examples: copied in at
// build time, so a kit is always the schemas of the commit it was built from.
val protocolFiles = tasks.register<Sync>("protocolFiles") {
    from(rootDir.resolve("../schemas")) { into("schemas") }
    into(layout.buildDirectory.dir("protocol"))
}
val protocolExamples = tasks.register<Sync>("protocolExamples") {
    from(rootDir.resolve("../examples")) { into("examples") }
    into(layout.buildDirectory.dir("protocol-examples"))
}
sourceSets {
    main { resources.srcDir(protocolFiles) }
    test { resources.srcDir(protocolExamples) }
}

tasks.shadowJar {
    archiveFileName = "couchdog-conformance.jar"
    mergeServiceFiles()
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
