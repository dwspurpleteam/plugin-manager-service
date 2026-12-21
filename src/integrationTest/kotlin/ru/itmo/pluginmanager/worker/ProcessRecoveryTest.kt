package ru.itmo.pluginmanager.worker

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import ru.itmo.pluginmanager.routes.ActivationSecrets
import ru.itmo.pluginmanager.support.manifest
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ProcessRecoveryTest {
    private val mapper = ObjectMapper().registerKotlinModule()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
    private data class Scheduler(val enabled: Boolean = true, val idleTimeout: String = "PT5M")

    private data class EndpointObservations(
        val metadataRequests: AtomicInteger = AtomicInteger(),
        val activationMessage: AtomicReference<String> = AtomicReference(),
        val controlRequests: AtomicInteger = AtomicInteger(),
        val eventRequests: AtomicInteger = AtomicInteger(),
    )

    /**
     * Тест проверяет восстановление после перезапуска JVM и обрыва первого запроса к реестру.
     * Ожидаемый результат: повторный запрос приводит к ACTIVE и однократной доставке команды,
     * появление latest 2.0.0 не меняет версию 1.0.0, после таймаута приходит команда остановки.
     */
    @Test
    @Timeout(120)
    fun `packaged service recovers committed work and keeps pinned version`() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            GenericContainer("redis:7-alpine").withExposedPorts(6379).use { redis ->
                postgres.start()
                redis.start()
                val observations = EndpointObservations()
                val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                server.createContext("/") { exchange ->
                    val body = when (exchange.requestURI.path) {
                        "/v1/plugins" -> {
                            if (observations.metadataRequests.incrementAndGet() == 1) {
                                exchange.close()
                                return@createContext
                            }
                            """{"items":[{"id":"plugin","name":"Name","description":"Desc","latestVersion":"1.0.0"}],
                                "page":1,"limit":20,"totalItems":1,"totalPages":1}"""
                        }

                        "/health" -> "{}"

                        "/activation" -> {
                            observations.controlRequests.incrementAndGet()
                            observations.activationMessage.set(exchange.requestBody.bufferedReader().readText())
                            "{}"
                        }

                        "/events" -> {
                            observations.eventRequests.incrementAndGet()
                            "{}"
                        }

                        else -> {
                            val plugin = manifest(health = "http://127.0.0.1:${server.address.port}/health")
                            mapper.writeValueAsString(
                                plugin.copy(
                                    backend = plugin.backend.copy(
                                        controlUrl = "http://127.0.0.1:${server.address.port}/activation",
                                        events = null,
                                    ),
                                ),
                            )
                        }
                    }
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
                    exchange.responseBody.use { it.write(body.toByteArray()) }
                }
                server.start()
                try {
                    recover(postgres, redis, server, observations)
                } finally {
                    server.stop(0)
                }
            }
        }
    }

    private fun recover(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        server: HttpServer,
        observations: EndpointObservations,
    ) {
        val port = ServerSocket(0).use { it.localPort }
        val base = "http://127.0.0.1:$port"
        var process = start(postgres, redis, server.address.port, port, Scheduler(enabled = false))
        try {
            await(process, "$base/v1/activations/00000000-0000-0000-0000-000000000000", 404)
            registerManifestSchema(base)
            val request = HttpRequest.newBuilder(URI("$base/v1/activations"))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        """
                        {
                          "callId":"recovery",
                          "pluginId":"plugin",
                          "requestedBy":"user",
                          "idempotencyKey":"key",
                          "pluginRegistryId":"recovery",
                          "initialContext":{
                            "callId":"recovery",
                            "participants":[],
                            "snapshot":{"capturedAt":"2026-11-08T12:00:00Z","source":"call-backend","consistency":"point-in-time"}
                          }
                        }
                        """.trimIndent(),
                    ),
                ).build()
            val created = http.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(202, created.statusCode())
            val id = mapper.readTree(created.body())["activationId"].asText()
            assertEquals("ACTIVATING", mapper.readTree(get("$base/v1/activations/$id").body())["state"].asText())
            stop(process)
            process = start(postgres, redis, server.address.port, port, Scheduler())
            val active = await(process, "$base/v1/activations/$id", 200, "ACTIVE")
            assertEquals("1.0.0", mapper.readTree(active.body())["pluginVersion"].asText())
            assertTrue(observations.metadataRequests.get() >= 2)
            assertEquals(200, get("$base/v1/activations/$id/signal-route").statusCode())
            assertActivationCommand(observations)
            val secret = mapper.readTree(observations.activationMessage.get())["activationSecret"].asText()
            assertTrue(ActivationSecrets("0123456789abcdef0123456789abcdef").matches("recovery", id, secret))
            val before = observations.metadataRequests.get()
            stop(process)
            server.createContext("/v1/plugins") { exchange ->
                observations.metadataRequests.incrementAndGet()
                val body = """{"items":[{"id":"plugin","name":"Name","description":"Desc","latestVersion":"2.0.0"}],
                    "page":1,"limit":20,"totalItems":1,"totalPages":1}"""
                exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            process = start(postgres, redis, server.address.port, port, Scheduler(idleTimeout = "PT3S"))
            val restored = await(process, "$base/v1/activations/$id", 200)
            assertEquals("1.0.0", mapper.readTree(restored.body())["pluginVersion"].asText())
            assertEquals(before, observations.metadataRequests.get())
            await(process, "$base/v1/activations/$id", 200, "STOPPED")
            assertIdleStop(observations, id)
        } finally {
            stop(process)
        }
    }

    private fun assertIdleStop(observations: EndpointObservations, id: String) {
        val command = mapper.readTree(observations.activationMessage.get())
        assertEquals("deactivate", command["operation"].asText())
        assertEquals("idle-timeout", command["requestedBy"].asText())
        assertEquals(id, command["activationId"].asText())
        assertEquals(2, observations.controlRequests.get())
    }

    private fun registerManifestSchema(base: String) {
        val schema = HttpRequest.newBuilder(URI("$base/v1/manifest-versions"))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"type":"object","properties":{"manifest-version":{"const":"0.1"}},"required":["manifest-version"]}
                    """.trimIndent(),
                ),
            ).build()
        assertEquals(201, http.send(schema, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    private fun assertActivationCommand(observations: EndpointObservations) {
        val message = mapper.readTree(observations.activationMessage.get())
        assertEquals("recovery", message["initialContext"]["callId"].asText())
        assertEquals("1.0", message["schemaVersion"].asText())
        assertEquals(1, observations.controlRequests.get())
        assertEquals(0, observations.eventRequests.get())
    }

    private fun start(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        registryPort: Int,
        port: Int,
        scheduler: Scheduler,
    ): Process {
        val builder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Dplugin-manager.registries.recovery.url=http://127.0.0.1:$registryPort",
            "-Dplugin-manager.activation.retry-delays=PT1S,PT2S",
            "-Dplugin-manager.activation.idle-timeout=${scheduler.idleTimeout}",
            "-jar",
            "build/quarkus-app/quarkus-run.jar",
        )
        builder.environment().putAll(
            mapOf(
                "DB_HOST" to postgres.host, "DB_PORT" to postgres.firstMappedPort.toString(),
                "DB_NAME" to postgres.databaseName, "DB_USERNAME" to postgres.username,
                "DB_PASSWORD" to postgres.password, "DB_MIGRATION_USERNAME" to postgres.username,
                "DB_MIGRATION_PASSWORD" to postgres.password,
                "REDIS_URL" to "redis://${redis.host}:${redis.firstMappedPort}",
                "QUARKUS_HTTP_HOST" to "127.0.0.1", "QUARKUS_HTTP_PORT" to port.toString(),
                "QUARKUS_SCHEDULER_ENABLED" to scheduler.enabled.toString(),
                "PLUGIN_MANAGER_ACTIVATION_SECRET_KEY" to "0123456789abcdef0123456789abcdef",
                "PLUGIN_MANAGER_ALLOW_INSECURE_ACTIVATION_DELIVERY" to "true",
            ),
        )
        val log = Path.of("build/process-recovery.log").toFile()
        val output = if (scheduler.enabled) ProcessBuilder.Redirect.appendTo(log) else ProcessBuilder.Redirect.to(log)
        return builder.redirectErrorStream(true).redirectOutput(output).start()
    }

    private fun get(url: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(2)).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun await(process: Process, url: String, status: Int, state: String? = null): HttpResponse<String> {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        var last = "No response"
        while (System.nanoTime() < deadline) {
            check(process.isAlive) { "JVM exited with code ${process.exitValue()} while waiting for $url" }
            val response = try {
                get(url)
            } catch (exception: IOException) {
                last = exception.toString()
                null
            }
            if (response != null) last = "HTTP ${response.statusCode()} ${response.body()}"
            if (response?.statusCode() == status && matchesState(response, state)) return response
            Thread.sleep(100)
        }
        error("Timed out waiting for $url (HTTP $status, state=$state). Last result: $last")
    }

    private fun matchesState(response: HttpResponse<String>, expected: String?): Boolean {
        if (expected == null) return true
        val actual = mapper.readTree(response.body())["state"].asText()
        check(actual != "FAILED") { "Activation failed: ${response.body()}" }
        return actual == expected
    }

    private fun stop(process: Process) {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
