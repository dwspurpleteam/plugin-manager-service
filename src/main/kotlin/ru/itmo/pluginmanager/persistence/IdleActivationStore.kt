package ru.itmo.pluginmanager.persistence

import java.time.Instant
import java.util.UUID

/** Восстановление активности и постановка бездействующих плагинов в очередь остановки. */
interface IdleActivationStore {
    /** Для каждой ACTIVE возвращает более позднее из времени активации и последней проверки прав. */
    suspend fun loadActivity(): Map<UUID, Instant>

    /** Повторно проверяет таймаут под блокировкой. Возвращает время новой активности либо null вне ACTIVE. */
    suspend fun deactivateIfIdle(activationId: UUID, cutoff: Instant): Instant?
}
