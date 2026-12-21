package ru.itmo.pluginmanager.worker

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.itmo.pluginmanager.persistence.ActivationActivity
import ru.itmo.pluginmanager.persistence.IdleActivationStore
import ru.itmo.pluginmanager.support.policy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class IdleActivationMonitorTest {
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val activity = ActivationActivity(clock)
    private val id = UUID.randomUUID()
    private val config = policy(mapOf("plugin-manager.activation.idle-timeout" to "PT10S"))

    private class Store(val snapshot: Map<UUID, Instant>) : IdleActivationStore {
        var loads = 0
        val checks = mutableListOf<Pair<UUID, Instant>>()
        var onCheck: () -> Instant? = { null }

        override suspend fun loadActivity(): Map<UUID, Instant> {
            loads++
            return snapshot
        }

        override suspend fun deactivateIfIdle(activationId: UUID, cutoff: Instant): Instant? {
            checks.add(activationId to cutoff)
            return onCheck()
        }
    }

    /**
     * Тест проверяет границу настроенного таймаута и работу с кешем между тиками.
     * Ожидаемый результат: ровно через 10 секунд ставится одна остановка, повторного чтения снимка нет.
     */
    @Test
    fun `expires at configured boundary and loads once`() = runBlocking {
        val recent = UUID.randomUUID()
        val store = Store(mapOf(id to now.minusSeconds(10), recent to now.minusSeconds(9)))
        val monitor = IdleActivationMonitor(store, activity, config, clock)
        repeat(3) { monitor.checkIdle() }
        assertEquals(1, store.loads)
        assertEquals(listOf(id to now.minusSeconds(10)), store.checks)
        assertEquals(setOf(recent), activity.expired(now).keys)
    }

    /**
     * Тест проверяет позднюю загрузку снимка и завершение запросов в обратном порядке.
     * Ожидаемый результат: старые отметки не затирают последнюю проверку, запросов на остановку нет.
     */
    @Test
    fun `older checks and startup snapshot cannot move activity backwards`() = runBlocking {
        val store = Store(mapOf(id to Instant.EPOCH))
        activity.record(id)
        activity.record(id, now.minusSeconds(30))
        IdleActivationMonitor(store, activity, config, clock).checkIdle()
        assertTrue(store.checks.isEmpty())
        assertEquals(now, activity.expired(now)[id])
    }

    /**
     * Тест проверяет повторную проверку в БД для новой активации после загрузки кеша.
     * Ожидаемый результат: свежая отметка из БД сохраняется в кеше и исключает повторную остановку.
     */
    @Test
    fun `expiry recheck refreshes cache for a new activation`() = runBlocking {
        val store = Store(emptyMap())
        val monitor = IdleActivationMonitor(store, activity, config, clock)
        monitor.checkIdle()
        activity.record(id, Instant.EPOCH)
        store.onCheck = { now }
        repeat(2) { monitor.checkIdle() }
        assertEquals(1, store.checks.size)
        assertEquals(now, activity.expired(now)[id])
    }
}
