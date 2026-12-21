package ru.itmo.pluginmanager.persistence

import jakarta.inject.Singleton
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Singleton
class ActivationActivity(private val clock: Clock) {
    private val lastActivity = ConcurrentHashMap<UUID, Instant>()

    fun record(id: UUID, at: Instant = clock.instant()) {
        lastActivity.merge(id, at, ::maxOf)
    }

    fun expired(cutoff: Instant): Map<UUID, Instant> = lastActivity.filterValues { it <= cutoff }

    fun remove(id: UUID, observed: Instant) {
        lastActivity.remove(id, observed)
    }
}
