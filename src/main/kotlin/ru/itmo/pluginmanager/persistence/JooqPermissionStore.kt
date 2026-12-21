package ru.itmo.pluginmanager.persistence

import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL.condition
import org.jooq.impl.DSL.`val`
import ru.itmo.pluginmanager.jooq.generated.Tables.ACTIVATION_ROUTE
import ru.itmo.pluginmanager.jooq.generated.Tables.PLUGIN_ACTIVATION
import ru.itmo.pluginmanager.jooq.generated.enums.ActivationState
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
class JooqPermissionStore(private val dsl: DSLContext, private val activity: ActivationActivity) : PermissionStore {
    override suspend fun recordRejection(callId: String, kind: Permission.Kind) {
        dsl.query(
            "INSERT INTO permission_check_event (call_id, kind, allowed) VALUES (left(?, 255), ?, false)",
            callId.replace("\u0000", ""),
            kind.name,
        ).awaitSingle()
    }

    override suspend fun permitted(
        callId: String,
        activationId: UUID?,
        permission: Permission,
    ): List<PermittedPlugin> {
        val activation = PLUGIN_ACTIVATION
        val scope = if (activationId == null) {
            activation.STATE.eq(ActivationState.ACTIVE)
        } else {
            activation.ACTIVATION_ID.eq(activationId)
                .and(activation.STATE.`in`(ActivationState.ACTIVE, ActivationState.ACTIVATING))
        }
        val checks = dsl.select(
            activation.ACTIVATION_ID,
            activation.PLUGIN_ID,
            activation.RESOLVED_VERSION,
            activation.STATE.eq(ActivationState.ACTIVE).`as`("active"),
            matches(permission).`as`("allowed"),
        )
            .from(activation)
            .join(ACTIVATION_ROUTE).on(ACTIVATION_ROUTE.ACTIVATION_ID.eq(activation.ACTIVATION_ID))
            .where(activation.CALL_ID.eq(callId))
            .and(activation.RESOLVED_VERSION.isNotNull)
            .and(scope)
            .forShare().of(activation)

        // Keep the shared lock until the event is written, so an idle stop cannot race a permission check.
        val rows = dsl.resultQuery(
            """
            WITH checks AS ({0}), logged AS (
                INSERT INTO permission_check_event (activation_id, call_id, kind, allowed)
                SELECT c.activation_id, left({1}, 255), {2}, COALESCE(c.allowed, false)
                FROM (VALUES (1)) AS request LEFT JOIN checks c ON true
                RETURNING activation_id, allowed, checked_at
            )
            SELECT c.activation_id, c.plugin_id, c.resolved_version, c.active, l.allowed, l.checked_at
            FROM checks c JOIN logged l USING (activation_id)
            """.trimIndent(),
            checks,
            `val`(callId),
            `val`(permission.kind.name),
        ).asFlow().toList()
        return rows.mapNotNull { row ->
            if (row.get("active", Boolean::class.java)) {
                activity.record(
                    row.get(activation.ACTIVATION_ID),
                    row.get("checked_at", OffsetDateTime::class.java).toInstant(),
                )
            }
            if (row.get("allowed", Boolean::class.java)) {
                PermittedPlugin(row.get(activation.PLUGIN_ID), row.get(activation.RESOLVED_VERSION))
            } else {
                null
            }
        }
    }

    private fun matches(permission: Permission): Condition = when (permission) {
        is Permission.Invalid -> condition("false")

        is Permission.Action -> condition("{0} = ANY(allowed_actions)", `val`(permission.name))

        is Permission.Media -> condition(
            "CAST({0} AS media_type) = ANY({1})",
            `val`(permission.type.name),
            ACTIVATION_ROUTE.MEDIA_TYPES,
        )

        is Permission.Event -> {
            val types = ACTIVATION_ROUTE.ALLOWED_EVENT_TYPES
            val explicit = condition("{0} = ANY({1})", `val`(permission.name), types)
            permission.group?.let {
                val group = condition("{0} = ANY({1})", `val`(it), ACTIVATION_ROUTE.ALLOWED_EVENT_GROUPS)
                explicit.or(types.isNull.and(group))
            } ?: explicit
        }
    }
}
