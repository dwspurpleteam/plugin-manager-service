package ru.itmo.pluginmanager.persistence

import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.DSLContext
import org.jooq.impl.DSL.field
import org.jooq.impl.DSL.name
import ru.itmo.pluginmanager.database.JooqTransaction
import ru.itmo.pluginmanager.domain.ActivationState
import ru.itmo.pluginmanager.domain.ErrorCode
import ru.itmo.pluginmanager.domain.PluginManagerException
import ru.itmo.pluginmanager.jooq.generated.Tables.ACTIVATION_WORK
import ru.itmo.pluginmanager.jooq.generated.Tables.PLUGIN_ACTIVATION
import ru.itmo.pluginmanager.jooq.generated.tables.records.PluginActivationRecord
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import ru.itmo.pluginmanager.jooq.generated.enums.ActivationState as DatabaseActivationState

@ApplicationScoped
class JooqIdleActivationStore(private val tx: JooqTransaction) : IdleActivationStore {
    override suspend fun loadActivity(): Map<UUID, Instant> = tx.transaction { dsl ->
        dsl.resultQuery(
            """
            SELECT a.activation_id, GREATEST(a.state_changed_at, (
                SELECT checked_at FROM permission_check_event WHERE activation_id = a.activation_id
                ORDER BY checked_at DESC LIMIT 1
            )) AS last_activity
            FROM plugin_activation a WHERE a.state = 'ACTIVE'
            """.trimIndent(),
        ).asFlow().toList().associate {
            it.get(PLUGIN_ACTIVATION.ACTIVATION_ID) to it.get("last_activity", OffsetDateTime::class.java).toInstant()
        }
    }

    override suspend fun deactivateIfIdle(activationId: UUID, cutoff: Instant): Instant? = tx.transaction { dsl ->
        // Match the worker lock order and read events in a fresh snapshot after locking the activation.
        dsl.selectFrom(ACTIVATION_WORK).where(ACTIVATION_WORK.ACTIVATION_ID.eq(activationId))
            .forUpdate().awaitFirstOrNull()
        val record = dsl.selectFrom(PLUGIN_ACTIVATION).where(PLUGIN_ACTIVATION.ACTIVATION_ID.eq(activationId))
            .and(PLUGIN_ACTIVATION.STATE.eq(DatabaseActivationState.ACTIVE))
            .forUpdate().awaitFirstOrNull() ?: return@transaction null
        val lastCheck = dsl.resultQuery(
            "SELECT checked_at FROM permission_check_event WHERE activation_id = ? ORDER BY checked_at DESC LIMIT 1",
            activationId,
        ).awaitFirstOrNull()?.get(0, OffsetDateTime::class.java)?.toInstant()
        val lastActivity = maxOf(record.stateChangedAt.toInstant(), lastCheck ?: Instant.MIN)
        if (lastActivity > cutoff) return@transaction lastActivity
        dsl.enqueueDeactivation(record, "idle-timeout", null)
        null
    }
}

internal val controlUrlUnknown = field(name("control_url_unknown"), Boolean::class.javaObjectType)

internal fun missingControlUrl() = PluginManagerException(
    ErrorCode.PLUGIN_DEACTIVATION_UNAVAILABLE,
    "Original plugin control URL is unavailable",
)

internal suspend fun DSLContext.enqueueDeactivation(
    record: PluginActivationRecord,
    requestedBy: String,
    activationLeaseUntil: OffsetDateTime?,
) {
    val activationId = record.activationId
    if (select(controlUrlUnknown).from(PLUGIN_ACTIVATION)
            .where(PLUGIN_ACTIVATION.ACTIVATION_ID.eq(activationId)).awaitSingle().value1() == true
    ) {
        throw missingControlUrl()
    }
    if (record.state != DatabaseActivationState.STOPPING) {
        changeState(record, ActivationState.STOPPING, null)
    }
    query(
        """
            INSERT INTO activation_work (activation_id, kind, requested_by, next_run_at)
            VALUES (?, 'DEACTIVATE', ?, COALESCE(?::timestamptz, clock_timestamp()))
            ON CONFLICT (activation_id) DO UPDATE
            SET kind = EXCLUDED.kind, requested_by = EXCLUDED.requested_by,
                next_run_at = EXCLUDED.next_run_at, attempt_count = 0, consecutive_health_failures = 0,
                lease_token = NULL, lease_until = NULL, last_error_code = NULL
        """.trimIndent(),
        activationId,
        requestedBy,
        activationLeaseUntil,
    ).awaitSingle()
}
