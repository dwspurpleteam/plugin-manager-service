package ru.itmo.pluginmanager.persistence

import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL.condition
import org.jooq.impl.DSL.`val`
import ru.itmo.pluginmanager.jooq.generated.Tables.ACTIVATION_ROUTE
import ru.itmo.pluginmanager.jooq.generated.Tables.PLUGIN_ACTIVATION
import ru.itmo.pluginmanager.jooq.generated.enums.ActivationState
import java.util.UUID

@ApplicationScoped
class JooqPermissionStore(private val dsl: DSLContext) : PermissionStore {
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
        return dsl.select(activation.PLUGIN_ID, activation.RESOLVED_VERSION)
            .from(activation)
            .join(ACTIVATION_ROUTE).on(ACTIVATION_ROUTE.ACTIVATION_ID.eq(activation.ACTIVATION_ID))
            .where(activation.CALL_ID.eq(callId))
            .and(activation.RESOLVED_VERSION.isNotNull)
            .and(scope)
            .and(matches(permission))
            .asFlow()
            .map { PermittedPlugin(it.value1(), it.value2()) }
            .toList()
    }

    private fun matches(permission: Permission): Condition = when (permission) {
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
