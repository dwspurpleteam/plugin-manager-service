package ru.itmo.pluginmanager.persistence

import ru.itmo.pluginmanager.domain.MediaType
import java.util.UUID

/** Условие отбора маршрутов для одной проверки прав. */
sealed class Permission(val kind: Kind) {
    enum class Kind { ACTION, EVENT, MEDIA }

    data class Action(val name: String) : Permission(Kind.ACTION)
    data class Event(val name: String, val group: String?) : Permission(Kind.EVENT)
    data class Media(val type: MediaType) : Permission(Kind.MEDIA)
    class Invalid(kind: Kind) : Permission(kind)
}

data class PermittedPlugin(val id: String, val version: String)

/** Проверяет разрешения и сохраняет результаты проверок по каждому маршруту. */
interface PermissionStore {
    /** Записывает отказ без подтверждённой привязки к активации. */
    suspend fun recordRejection(callId: String, kind: Permission.Kind)

    /** Для всего звонка выбирает ACTIVE, для проверенной активации также допускает ACTIVATING с маршрутом. */
    suspend fun permitted(callId: String, activationId: UUID?, permission: Permission): List<PermittedPlugin>
}
