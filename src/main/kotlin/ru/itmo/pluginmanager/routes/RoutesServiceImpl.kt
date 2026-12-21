package ru.itmo.pluginmanager.routes

import jakarta.enterprise.context.ApplicationScoped
import ru.itmo.pluginmanager.persistence.Permission
import ru.itmo.pluginmanager.persistence.PermissionStore
import ru.itmo.pluginmanager.persistence.PermittedPlugin
import ru.itmo.pluginmanager.routes.v1.CheckActionPermissionRequest
import ru.itmo.pluginmanager.routes.v1.CheckActionPermissionResponse
import ru.itmo.pluginmanager.routes.v1.CheckEventPermissionRequest
import ru.itmo.pluginmanager.routes.v1.CheckEventPermissionResponse
import ru.itmo.pluginmanager.routes.v1.CheckMediaPermissionRequest
import ru.itmo.pluginmanager.routes.v1.CheckMediaPermissionResponse
import ru.itmo.pluginmanager.routes.v1.EventType
import ru.itmo.pluginmanager.routes.v1.PluginInfo
import java.util.UUID
import ru.itmo.pluginmanager.domain.MediaType as ManifestMediaType
import ru.itmo.pluginmanager.routes.v1.MediaType as RouteMediaType

@ApplicationScoped
class RoutesServiceImpl(private val permissions: PermissionStore, private val secrets: ActivationSecrets) :
    RoutesService {
    override suspend fun checkAction(request: CheckActionPermissionRequest): CheckActionPermissionResponse {
        val action = request.action.takeIf { it.isNotBlank() && '\u0000' !in it }
            ?.let(Permission::Action) ?: Permission.Invalid(Permission.Kind.ACTION)
        val allowed = permitted(request.callId, request.activationId, request.activationSecret, action).isNotEmpty()
        return CheckActionPermissionResponse.newBuilder().setAllowed(allowed).build()
    }

    override suspend fun getPermissionsForEvent(request: CheckEventPermissionRequest): CheckEventPermissionResponse {
        val event = request.eventType.eventName()?.let { Permission.Event(it, request.eventType.groupName()) }
            ?: Permission.Invalid(Permission.Kind.EVENT)
        val pluginIds = permitted(request.callId, request.activationId, request.activationSecret, event)
            .map { it.id }.distinct()
        return CheckEventPermissionResponse.newBuilder()
            .setEventTypeValue(request.eventTypeValue)
            .setCanSend(pluginIds.isNotEmpty())
            .addAllPluginIds(pluginIds)
            .build()
    }

    override suspend fun getPermissionsForMedia(request: CheckMediaPermissionRequest): CheckMediaPermissionResponse {
        val media = request.mediaType.manifestMediaType()?.let(Permission::Media)
            ?: Permission.Invalid(Permission.Kind.MEDIA)
        val pluginIds = permitted(request.callId, request.activationId, request.activationSecret, media)
            .map { plugin ->
                PluginInfo.newBuilder()
                    .setPluginId(plugin.id)
                    .setPluginVersion(plugin.version)
                    .build()
            }
            .distinct()
        return CheckMediaPermissionResponse.newBuilder()
            .setMediaTypeValue(request.mediaTypeValue)
            .setCanSend(pluginIds.isNotEmpty())
            .addAllPlugins(pluginIds)
            .build()
    }

    private suspend fun permitted(
        callId: String,
        activationId: String,
        secret: String,
        permission: Permission,
    ): List<PermittedPlugin> {
        val id = activationId.takeIf { it.isNotEmpty() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val byCall = activationId.isEmpty() && permission.kind != Permission.Kind.ACTION
        val authenticated = byCall || (id != null && secrets.matches(callId, activationId, secret))
        if (!authenticated || '\u0000' in callId) {
            permissions.recordRejection(callId, permission.kind)
            return emptyList()
        }
        return permissions.permitted(callId, id, permission)
    }

    private fun EventType.eventName(): String? = eventNames[this]

    private fun EventType.groupName(): String? = when (this) {
        EventType.EVENT_TYPE_PARTICIPANT_JOINED,
        EventType.EVENT_TYPE_PARTICIPANT_LEFT,
        EventType.EVENT_TYPE_PARTICIPANT_CONNECTION_ABORTED,
        EventType.EVENT_TYPE_PARTICIPANT_RECONNECTING,
        EventType.EVENT_TYPE_PARTICIPANT_RECONNECTED,
        EventType.EVENT_TYPE_PARTICIPANT_KICKED,
        -> "participant"

        EventType.EVENT_TYPE_MEDIA_AUDIO_MUTED,
        EventType.EVENT_TYPE_MEDIA_AUDIO_UNMUTED,
        EventType.EVENT_TYPE_MEDIA_VIDEO_ENABLED,
        EventType.EVENT_TYPE_MEDIA_VIDEO_DISABLED,
        EventType.EVENT_TYPE_MEDIA_SCREEN_SHARE_STARTED,
        EventType.EVENT_TYPE_MEDIA_SCREEN_SHARE_STOPPED,
        EventType.EVENT_TYPE_MEDIA_TRACK_PUBLISHED,
        EventType.EVENT_TYPE_MEDIA_TRACK_UNPUBLISHED,
        -> "media"

        EventType.EVENT_TYPE_INTERACTION_CHAT_MESSAGE_RECEIVED -> "interaction"

        EventType.EVENT_TYPE_CALL_STARTED,
        EventType.EVENT_TYPE_CALL_ENDED,
        -> "call"

        else -> null
    }

    private fun RouteMediaType.manifestMediaType(): ManifestMediaType? = when (this) {
        RouteMediaType.MEDIA_TYPE_AUDIO -> ManifestMediaType.AUDIO
        RouteMediaType.MEDIA_TYPE_VIDEO -> ManifestMediaType.VIDEO
        RouteMediaType.MEDIA_TYPE_SCREEN_SHARE -> ManifestMediaType.SCREEN_SHARE
        RouteMediaType.MEDIA_TYPE_SCREEN_SHARE_AUDIO -> ManifestMediaType.SCREEN_SHARE_AUDIO
        else -> null
    }

    private companion object {
        val eventNames = mapOf(
            EventType.EVENT_TYPE_PARTICIPANT_JOINED to "participant.joined",
            EventType.EVENT_TYPE_PARTICIPANT_LEFT to "participant.left",
            EventType.EVENT_TYPE_PARTICIPANT_CONNECTION_ABORTED to "participant.connection_aborted",
            EventType.EVENT_TYPE_PARTICIPANT_RECONNECTING to "participant.reconnecting",
            EventType.EVENT_TYPE_PARTICIPANT_RECONNECTED to "participant.reconnected",
            EventType.EVENT_TYPE_PARTICIPANT_KICKED to "participant.kicked",
            EventType.EVENT_TYPE_MEDIA_AUDIO_MUTED to "media.audio_muted",
            EventType.EVENT_TYPE_MEDIA_AUDIO_UNMUTED to "media.audio_unmuted",
            EventType.EVENT_TYPE_MEDIA_VIDEO_ENABLED to "media.video_enabled",
            EventType.EVENT_TYPE_MEDIA_VIDEO_DISABLED to "media.video_disabled",
            EventType.EVENT_TYPE_MEDIA_SCREEN_SHARE_STARTED to "media.screen_share_started",
            EventType.EVENT_TYPE_MEDIA_SCREEN_SHARE_STOPPED to "media.screen_share_stopped",
            EventType.EVENT_TYPE_MEDIA_TRACK_PUBLISHED to "media.track_published",
            EventType.EVENT_TYPE_MEDIA_TRACK_UNPUBLISHED to "media.track_unpublished",
            EventType.EVENT_TYPE_INTERACTION_CHAT_MESSAGE_RECEIVED to "interaction.chat_message_received",
            EventType.EVENT_TYPE_CALL_STARTED to "call.started",
            EventType.EVENT_TYPE_CALL_ENDED to "call.ended",
        )
    }
}
