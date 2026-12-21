package ru.itmo.pluginmanager.persistence

import io.grpc.CallOptions
import io.grpc.ManagedChannelBuilder
import io.grpc.MethodDescriptor
import io.grpc.protobuf.ProtoUtils
import io.grpc.stub.ClientCalls
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.itmo.pluginmanager.database.JooqTransaction
import ru.itmo.pluginmanager.database.PostgresTestResource
import ru.itmo.pluginmanager.domain.ActivationRequest
import ru.itmo.pluginmanager.domain.ActivationRoute
import ru.itmo.pluginmanager.domain.ActivationState
import ru.itmo.pluginmanager.domain.MediaType
import ru.itmo.pluginmanager.domain.PluginSelection
import ru.itmo.pluginmanager.routes.ActivationSecrets
import ru.itmo.pluginmanager.routes.RoutesServiceImpl
import ru.itmo.pluginmanager.routes.v1.CheckActionPermissionRequest
import ru.itmo.pluginmanager.routes.v1.CheckEventPermissionRequest
import ru.itmo.pluginmanager.routes.v1.CheckEventPermissionResponse
import ru.itmo.pluginmanager.routes.v1.CheckMediaPermissionRequest
import ru.itmo.pluginmanager.routes.v1.EventType
import ru.itmo.pluginmanager.worker.WorkKind
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import ru.itmo.pluginmanager.routes.v1.MediaType as RouteMediaType

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class IdleActivationTest {
    @Inject
    lateinit var tx: JooqTransaction

    @Inject
    lateinit var activations: ActivationStore

    @Inject
    lateinit var idle: IdleActivationStore

    @Inject
    lateinit var activity: ActivationActivity

    @Inject
    lateinit var permissions: PermissionStore

    @Inject
    lateinit var work: WorkStore

    @Inject
    @ConfigProperty(name = "quarkus.grpc.server.test-port", defaultValue = "9001")
    var grpcPort: Int = 0

    private val secrets = ActivationSecrets("0123456789abcdef0123456789abcdef")
    private val routes get() = RoutesServiceImpl(permissions, secrets)

    @BeforeEach
    fun reset() {
        runBlocking {
            tx.transaction { dsl ->
                dsl.query(
                    "TRUNCATE permission_check_event, activation_work, activation_state_history, activation_route, " +
                        "plugin_activation",
                ).awaitFirstOrNull()
            }
        }
    }

    private suspend fun activate(plugin: String, allowed: Boolean = true): UUID {
        val id = activations.register(ActivationRequest("call", plugin, "user", plugin)).activationId
        val lease = work.claim(WorkKind.ACTIVATE, 1, Duration.ofSeconds(30)).single()
        activations.pinSelection(lease, PluginSelection(plugin, "1", "registry"))
        activations.saveRoute(
            lease,
            ActivationRoute(
                UUID.randomUUID(),
                id,
                "https://example.org/control",
                if (allowed) setOf("participant.joined") else null,
                null,
                "https://example.org/health",
                if (allowed) setOf(MediaType.AUDIO) else emptySet(),
            ),
        )
        activations.activate(lease, Instant.EPOCH)
        return id
    }

    private fun checkEvent(request: CheckEventPermissionRequest): CheckEventPermissionResponse {
        val method = MethodDescriptor.newBuilder<CheckEventPermissionRequest, CheckEventPermissionResponse>()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("routes.v1.RoutesService/CheckEventPermission")
            .setRequestMarshaller(ProtoUtils.marshaller(CheckEventPermissionRequest.getDefaultInstance()))
            .setResponseMarshaller(ProtoUtils.marshaller(CheckEventPermissionResponse.getDefaultInstance()))
            .build()
        val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpcPort).usePlaintext().build()
        return try {
            val options = CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS)
            ClientCalls.blockingUnaryCall(channel, method, options, request)
        } finally {
            channel.shutdownNow()
        }
    }

    private suspend fun events() = tx.transaction { dsl ->
        dsl.resultQuery(
            "SELECT activation_id, kind, allowed FROM permission_check_event ORDER BY checked_at, kind",
        ).asFlow().toList().map { Triple(it.get(0), it.get(1), it.get(2)) }
    }

    /**
     * Тест проверяет учёт событий и медиа без activationId для двух разных плагинов звонка.
     * Ожидаемый результат: ответ содержит только разрешённый плагин, обе проверки продлевают обе активации.
     */
    @Test
    fun `call checks refresh both allowed and denied plugins`() = runBlocking {
        val first = activate("first")
        val second = activate("second", false)
        val event = CheckEventPermissionRequest.newBuilder().setCallId("call")
            .setEventType(EventType.EVENT_TYPE_PARTICIPANT_JOINED).build()
        val media = CheckMediaPermissionRequest.newBuilder().setCallId("call")
            .setMediaType(RouteMediaType.MEDIA_TYPE_AUDIO).build()
        assertEquals(listOf("first"), checkEvent(event).pluginIdsList)
        assertEquals(listOf("first"), routes.getPermissionsForMedia(media).pluginsList.map { it.pluginId })
        val stored = events()
        assertEquals(4, stored.size)
        for (kind in listOf("EVENT", "MEDIA")) {
            assertTrue(Triple(first, kind, true) in stored)
            assertTrue(Triple(second, kind, false) in stored)
        }
        val snapshot = idle.loadActivity()
        for (id in listOf(first, second)) {
            assertEquals(snapshot.getValue(id), activity.expired(Instant.MAX)[id])
        }
    }

    /**
     * Тест проверяет адресный отказ, неверный секрет и несовпадение звонка.
     * Ожидаемый результат: только первый отказ связан с активацией и отменяет устаревшее решение об остановке.
     */
    @Test
    fun `only authenticated and bound action denials extend activity`() = runBlocking {
        val id = activate("first")
        val other = activate("second")
        val before = idle.loadActivity()
        val request = CheckActionPermissionRequest.newBuilder().setCallId("call").setActivationId(id.toString())
            .setActivationSecret(secrets.issue("call", id.toString())).setAction("forbidden").build()
        assertFalse(routes.checkAction(request).allowed)
        val latest = idle.loadActivity().getValue(id)
        assertTrue(latest > before.getValue(id))
        assertEquals(latest, idle.deactivateIfIdle(id, before.getValue(id)))
        assertEquals(ActivationState.ACTIVE, activations.find(id)?.state)
        assertFalse(routes.checkAction(request.toBuilder().setActivationSecret("wrong").build()).allowed)
        val wrongCall = request.toBuilder().setCallId("wrong").setActivationSecret(secrets.issue("wrong", "$id"))
        assertFalse(routes.checkAction(wrongCall.build()).allowed)
        val stored = events()
        assertEquals(3, stored.size)
        assertEquals(1, stored.count { it == Triple(id, "ACTION", false) })
        assertEquals(2, stored.count { it == Triple(null, "ACTION", false) })
        assertEquals(latest, idle.loadActivity()[id])
        assertEquals(before[other], idle.loadActivity()[other])
        assertEquals(2, JooqMaintenanceStore(tx).deletePermissionChecksBefore(latest.plusSeconds(60), 2))
        assertEquals(1, events().size)
    }

    /**
     * Тест проверяет активацию без единого запроса прав и повторный тик после истечения таймаута.
     * Ожидаемый результат: отсчёт идёт от ACTIVE, создаётся одно задание DEACTIVATE и одна запись STOPPING.
     */
    @Test
    fun `activation without checks expires from active transition exactly once`() = runBlocking {
        val id = activate("unused")
        val activated = activations.find(id)!!.stateChangedAt
        assertEquals(activated, idle.loadActivity()[id])
        assertTrue(id in activity.expired(Instant.MAX))
        assertEquals(activated, idle.deactivateIfIdle(id, activated.minusSeconds(1)))
        repeat(2) { assertNull(idle.deactivateIfIdle(id, activated)) }
        assertEquals(ActivationState.STOPPING, activations.find(id)?.state)
        assertTrue(idle.loadActivity().isEmpty())
        val lease = work.claim(WorkKind.DEACTIVATE, 2, Duration.ofSeconds(30)).single()
        assertEquals("idle-timeout", lease.requestedBy)
        assertEquals(id, lease.activationId)
        val count = tx.transaction { dsl ->
            dsl.resultQuery("SELECT count(*) FROM activation_state_history WHERE to_state = 'STOPPING'").awaitSingle()
        }
        assertEquals(1L, count.get(0))
    }
}
