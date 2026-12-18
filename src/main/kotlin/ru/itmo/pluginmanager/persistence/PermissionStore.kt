package ru.itmo.pluginmanager.persistence

import ru.itmo.pluginmanager.domain.MediaType
import java.util.UUID

/** Условие отбора маршрутов для одной проверки прав. */
sealed interface Permission {
    data class Action(val name: String) : Permission
    data class Event(val name: String, val group: String?) : Permission
    data class Media(val type: MediaType) : Permission
}

data class PermittedPlugin(val id: String, val version: String)

/** Читает разрешения по сохранённым маршрутам без загрузки полного состояния плагинов. */
interface PermissionStore {
    /** Для всего звонка выбирает ACTIVE, для проверенной активации также допускает ACTIVATING с маршрутом. */
    suspend fun permitted(callId: String, activationId: UUID?, permission: Permission): List<PermittedPlugin>
}
