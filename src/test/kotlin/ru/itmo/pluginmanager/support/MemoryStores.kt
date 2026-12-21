package ru.itmo.pluginmanager.support

import ru.itmo.pluginmanager.domain.Activation
import ru.itmo.pluginmanager.domain.ActivationRequest
import ru.itmo.pluginmanager.domain.ActivationRoute
import ru.itmo.pluginmanager.domain.ActivationState
import ru.itmo.pluginmanager.domain.ErrorCode
import ru.itmo.pluginmanager.domain.PluginManagerException
import ru.itmo.pluginmanager.domain.PluginSelection
import ru.itmo.pluginmanager.domain.RegistrationResult
import ru.itmo.pluginmanager.persistence.ActivationStore
import ru.itmo.pluginmanager.persistence.Permission
import ru.itmo.pluginmanager.persistence.PermissionStore
import ru.itmo.pluginmanager.persistence.PermittedPlugin
import ru.itmo.pluginmanager.persistence.WorkStore
import ru.itmo.pluginmanager.worker.WorkKind
import ru.itmo.pluginmanager.worker.WorkLease
import java.time.Duration
import java.time.Instant
import java.util.UUID

class MemoryStores :
    ActivationStore,
    PermissionStore,
    WorkStore {
    var activation = Activation(
        UUID.randomUUID(),
        ActivationRequest("call", "plugin", "user", "key"),
        null,
        ActivationState.ACTIVATING,
        1,
        Instant.EPOCH,
        Instant.EPOCH,
        null,
    )
    var savedRoute: ActivationRoute? = null
    var savedControlUrl: String? = null
    var retried = false
    var deactivationRequestedBy: String? = null
    var checked: Boolean? = null
    val lease get() = WorkLease(activation.activationId, UUID.randomUUID(), WorkKind.ACTIVATE, Instant.MAX, 1, 0)

    override suspend fun register(request: ActivationRequest) = RegistrationResult(activation.activationId, true)
    override suspend fun beginDeactivation(activationId: UUID, requestedBy: String): Activation {
        val current = find(activationId)
            ?: throw PluginManagerException(ErrorCode.ACTIVATION_NOT_FOUND, "Activation not found")
        if (current.state != ActivationState.STOPPED && current.state != ActivationState.STOPPING) {
            activation = current.copy(state = ActivationState.STOPPING, failureCode = null)
            deactivationRequestedBy = requestedBy
        }
        return activation
    }

    override suspend fun completeDeactivation(lease: WorkLease) {
        val current = find(lease.activationId)
            ?: throw PluginManagerException(ErrorCode.ACTIVATION_NOT_FOUND, "Activation not found")
        if (current.state != ActivationState.STOPPED) {
            activation = current.copy(
                state = ActivationState.STOPPED,
                stateRevision = current.stateRevision + 1,
                stateChangedAt = Instant.now(),
                failureCode = null,
            )
            savedRoute = null
            deactivationRequestedBy = null
        }
    }
    override suspend fun find(activationId: UUID) = activation.takeIf { it.activationId == activationId }
    override suspend fun recordRejection(callId: String, kind: Permission.Kind) = Unit

    override suspend fun permitted(
        callId: String,
        activationId: UUID?,
        permission: Permission,
    ): List<PermittedPlugin> {
        val route = savedRoute
        val selection = activation.selection
        if (route == null || selection == null) return emptyList()
        val visible = activation.state == ActivationState.ACTIVE ||
            (activationId != null && activation.state == ActivationState.ACTIVATING)
        val matches = when (permission) {
            is Permission.Invalid -> false

            is Permission.Action -> permission.name in route.allowedActions

            is Permission.Media -> permission.type in route.allowedMediaTypes

            is Permission.Event -> route.allowedEventTypes?.contains(permission.name)
                ?: (permission.group in route.allowedEventGroups.orEmpty())
        }
        return listOf(PermittedPlugin(activation.request.pluginId, selection.pluginVersion)).filter {
            visible && matches && callId == activation.request.callId &&
                (activationId == null || activationId == activation.activationId)
        }
    }

    override suspend fun route(activationId: UUID) = savedRoute
    override suspend fun controlUrl(activationId: UUID) = savedControlUrl

    override suspend fun verifyActivationLease(lease: WorkLease) {
        if (activation.state != ActivationState.ACTIVATING) {
            throw PluginManagerException(ErrorCode.LEASE_LOST, "Activation lease revoked")
        }
    }

    override suspend fun pinSelection(lease: WorkLease, selection: PluginSelection) {
        activation = activation.copy(selection = selection)
    }
    override suspend fun saveRoute(lease: WorkLease, route: ActivationRoute) {
        savedRoute = route
        savedControlUrl = route.signalDst
    }
    override suspend fun activate(lease: WorkLease, nextHealthcheckAt: Instant) {
        checkNotNull(savedRoute)
        activation = activation.copy(state = ActivationState.ACTIVE)
    }
    override suspend fun fail(lease: WorkLease, reason: ErrorCode) {
        activation = activation.copy(state = ActivationState.FAILED, failureCode = reason)
    }
    override suspend fun claim(kind: WorkKind, limit: Int, leaseDuration: Duration) = emptyList<WorkLease>()
    override suspend fun retryDelivery(lease: WorkLease, nextRunAt: Instant, reason: ErrorCode) {
        retried = true
    }
    override suspend fun recordHealthcheck(
        lease: WorkLease,
        healthy: Boolean,
        nextRunAt: Instant,
        failureThreshold: Int,
    ) {
        checked = healthy
    }
}
