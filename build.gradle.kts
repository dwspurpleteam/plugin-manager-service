import org.gradle.kotlin.dsl.sourceSets
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.org.jetbrains.kotlin.jvm)
    alias(libs.plugins.org.jetbrains.kotlin.plugin.allopen)
    alias(libs.plugins.io.quarkus)
    alias(libs.plugins.dev.detekt)
    alias(libs.plugins.io.github.mvettosi.tomlify)
}

repositories {
    mavenCentral()
    mavenLocal()
}

apply(from = "scripts/detekt.gradle.kts")
apply(from = "scripts/generate-jooq.gradle.kts")
apply(from = "scripts/generate-protobuf.gradle.kts")

tasks.register<Exec>("loadTest") {
    group = "verification"
    description = "Runs a local k6 load test against the Docker Compose stack."
    val runtime = providers.gradleProperty("loadRuntime")
        .orElse(providers.environmentVariable("LOAD_TEST_RUNTIME"))
        .orElse("jvm")
        .get()
    if (runtime == "jvm") {
        dependsOn(tasks.named("assemble"))
    }
    environment("LOAD_TEST_RUNTIME", runtime)

    val scenario = providers.gradleProperty("scenario").orElse("mixed")
    commandLine("bash", "load-tests/run.sh", scenario.get())

    val parameters = mapOf(
        "loadNativeImage" to "LOAD_TEST_NATIVE_IMAGE",
        "activations" to "ACTIVATIONS",
        "perCall" to "PER_CALL",
        "durationSeconds" to "DURATION_SECONDS",
        "warmupSeconds" to "WARMUP_SECONDS",
        "rps" to "RPS",
        "lifecycleRate" to "LIFECYCLE_RATE",
        "lifecycleVus" to "LIFECYCLE_VUS",
        "vus" to "VUS",
        "rpc" to "RPC",
        "grpcP99Ms" to "GRPC_P99_MS",
        "probeMaxGapMs" to "PROBE_MAX_GAP_MS",
        "probeDelayMs" to "PROBE_DELAY_MS",
        "probeStatus" to "PROBE_STATUS",
    )
    parameters.forEach { (property, variable) ->
        providers.gradleProperty(property).orNull?.let { environment(variable, it) }
    }
}

val integrationTest = sourceSets.getByName("integrationTest")
configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
integrationTest.compileClasspath += sourceSets.main.get().output
integrationTest.runtimeClasspath += sourceSets.main.get().output
integrationTest.compileClasspath += sourceSets.test.get().output
integrationTest.runtimeClasspath += sourceSets.test.get().output

val integrationTestTask = tasks.register<Test>("integrationTest") {
    description = "Runs JVM integration tests against isolated infrastructure."
    group = "verification"
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
    shouldRunAfter(tasks.test)
    dependsOn("quarkusBuild")
}

val nativeImageTest = sourceSets.create("nativeImageTest") {
    kotlin.srcDir("src/nativeTest/kotlin")
}
configurations[nativeImageTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[nativeImageTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
nativeImageTest.compileClasspath += sourceSets.main.get().output
nativeImageTest.runtimeClasspath += sourceSets.main.get().output

val nativeTestTask = tasks.register<Test>("nativeTest") {
    description = "Runs tests against the native executable."
    group = "verification"
    testClassesDirs = nativeImageTest.output.classesDirs
    classpath = nativeImageTest.runtimeClasspath
    useJUnitPlatform()
    shouldRunAfter(integrationTestTask)
    dependsOn("quarkusBuild")

    val nativeRunner = layout.buildDirectory.file("${project.name}-${project.version}-runner")
    inputs.file(nativeRunner)
    systemProperty("native.runner.path", nativeRunner.get().asFile.absolutePath)
}
dependencies {
    implementation(enforcedPlatform(libs.io.quarkus.platform.quarkus.bom))
    implementation(libs.org.semver4j.semver4j)

    // Kotlin и CDI
    implementation(libs.io.quarkus.quarkus.kotlin)
    implementation(libs.io.quarkus.quarkus.container.image.docker)
    implementation(libs.org.jetbrains.kotlin.kotlin.stdlib.jdk8)
    implementation(libs.io.quarkus.quarkus.arc)

    // Входящие REST-запросы и JSON
    implementation(libs.io.quarkus.quarkus.rest.kotlin)
    implementation(libs.io.quarkus.quarkus.rest.jackson)
    implementation(libs.io.quarkus.quarkus.smallrye.openapi)
    implementation(libs.io.quarkus.quarkus.smallrye.health)

    // Исходящие REST-запросы
    implementation(libs.io.quarkus.quarkus.rest.client.jackson)

    // gRPC
    implementation(libs.io.quarkus.quarkus.grpc)
    implementation(libs.io.smallrye.reactive.mutiny.kotlin)

    // Миграции через JDBC
    implementation(libs.io.quarkus.quarkus.flyway)
    implementation(libs.org.flywaydb.flyway.database.postgresql)
    implementation(libs.io.quarkus.quarkus.jdbc.postgresql)

    // Планировщик
    implementation(libs.io.quarkus.quarkus.quartz)

    // jOOQ runtime и coroutine API
    implementation(libs.org.jooq.jooq)
    implementation(libs.org.jooq.jooq.kotlin)
    implementation(libs.org.jooq.jooq.kotlin.coroutines)

    // Реактивный доступ к PostgreSQL
    implementation(libs.io.micrometer.micrometer.core)
    implementation(libs.org.locationtech.jts.core)
    implementation(libs.org.postgresql.r2dbc.postgresql)
    implementation(libs.io.r2dbc.r2dbc.pool)
    implementation(libs.org.jetbrains.kotlinx.kotlinx.coroutines.reactive)
    implementation(libs.io.quarkus.quarkus.redis.client)
    implementation(libs.com.fasterxml.jackson.module.kotlin)
    implementation(libs.com.networknt.json.schema.validator)

    testImplementation(libs.io.quarkus.quarkus.junit)
    testImplementation(libs.io.rest.assured.rest.assured)
    testImplementation(libs.org.testcontainers.testcontainers.postgresql)
    testImplementation(libs.org.testcontainers.testcontainers)

    detektPlugins(libs.dev.detekt.rules.ktlint.wrapper)

}

val lintDependencyDeclarations = tasks.register("lintDependencyDeclarations") {
    group = "verification"
    description = "Rejects string dependency coordinates in Gradle Kotlin DSL scripts."

    val gradleScripts = files(
        layout.projectDirectory.file("build.gradle.kts"),
        layout.projectDirectory.file("settings.gradle.kts"),
        layout.projectDirectory.dir("scripts").asFileTree.matching {
            include("*.gradle.kts")
        },
    )
    inputs.files(gradleScripts)

    doLast {
        val directStringNotation = Regex(
            """(?m)^\s*(?:api|implementation|compileOnly|runtimeOnly|annotationProcessor|classpath|kapt|ksp|detektPlugins|[A-Za-z][A-Za-z0-9]*(?:Api|Implementation|CompileOnly|RuntimeOnly))\s*\(\s*(?:(?:enforcedPlatform|platform)\s*\(\s*)?[\"'][^\"'\r\n]+:[^\"'\r\n]+[\"']"""
        )
        val addStringNotation = Regex(
            """(?m)^\s*add\s*\(\s*[^,]+,\s*(?:(?:enforcedPlatform|platform)\s*\(\s*)?[\"'][^\"'\r\n]+:[^\"'\r\n]+[\"']"""
        )
        val namedStringNotation = Regex(
            """(?m)^\s*(?:api|implementation|compileOnly|runtimeOnly|annotationProcessor|classpath|kapt|ksp|detektPlugins|[A-Za-z][A-Za-z0-9]*(?:Api|Implementation|CompileOnly|RuntimeOnly))\s*\([^)]*\b(?:group|name|module)\s*=\s*[\"']"""
        )

        val violations = gradleScripts.files.flatMap { script ->
            val content = script.readText()
            (directStringNotation.findAll(content) +
                    addStringNotation.findAll(content) +
                    namedStringNotation.findAll(content))
                .map { match ->
                    val line = content.take(match.range.first).count { it == '\n' } + 1
                    "${script.relativeTo(rootDir)}:$line"
                }
                .toList()
        }

        check(violations.isEmpty()) {
            "Use the version catalog instead of string dependency coordinates:\n${violations.joinToString("\n")}"
        }
    }
}

tasks.named("check") {
    dependsOn(lintDependencyDeclarations)
    dependsOn(integrationTestTask)
    dependsOn(nativeTestTask)
}

group = "ru.itmo"
version = "1.0.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

allOpen {
    annotation("jakarta.ws.rs.Path")
    annotation("jakarta.enterprise.context.ApplicationScoped")
    annotation("jakarta.persistence.Entity")
    annotation("io.quarkus.test.junit.QuarkusTest")
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        javaParameters = true
    }
}

sourceSets.main {
    kotlin.srcDir(layout.buildDirectory.dir("generated/sources/protobuf/main/kotlin"))
}
