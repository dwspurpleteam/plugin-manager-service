package ru.itmo.pluginmanager.worker

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.itmo.pluginmanager.persistence.MaintenanceStore
import ru.itmo.pluginmanager.persistence.WorkStore
import ru.itmo.pluginmanager.support.MemoryStores
import ru.itmo.pluginmanager.support.policy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class BackgroundContractTest {
    /**
     * Тест проверяет лимит захвата работы и отдельную очистку без удаления активаций.
     * Ожидаемый результат: захват ограничен настройкой, процессоры и все операции очистки вызываются.
     */
    @Test
    fun `dispatch respects concurrency and executes maintenance ports`() = runBlocking {
        val memory = MemoryStores()
        val processed = AtomicInteger()
        var history = false
        var routes = false
        var batches = 0
        val work = object : WorkStore by memory {
            override suspend fun claim(kind: WorkKind, limit: Int, leaseDuration: Duration): List<WorkLease> {
                assertTrue(limit <= 2)
                return List(limit) { memory.lease.copy(kind = kind) }
            }
        }
        val activation = object : WorkerProcessor {
            override val kind = WorkKind.ACTIVATE
            override suspend fun process(lease: WorkLease) {
                delay(10)
                processed.incrementAndGet()
            }
        }
        val health = object : WorkerProcessor {
            override val kind = WorkKind.HEALTHCHECK
            override suspend fun process(lease: WorkLease) {
                processed.incrementAndGet()
            }
        }
        val deactivation = object : WorkerProcessor {
            override val kind = WorkKind.DEACTIVATE
            override suspend fun process(lease: WorkLease) {
                processed.incrementAndGet()
            }
        }
        val maintenance = object : MaintenanceStore {
            override suspend fun deleteHistoryBefore(cutoff: Instant, limit: Int): Int {
                history = true
                return 0
            }
            override suspend fun deletePermissionChecksBefore(cutoff: Instant, limit: Int): Int =
                if (++batches == 1) limit else 0

            override suspend fun deleteInactiveRoutes(limit: Int): Int {
                routes = true
                return 0
            }
        }
        val jobs: BackgroundJobs = DefaultBackgroundJobs(
            work,
            mutableListOf(activation, health, deactivation),
            maintenance,
            policy(mapOf("plugin-manager.activation.concurrency" to "2", "plugin-manager.health.concurrency" to "2")),
            Clock.systemUTC(),
        )
        jobs.runTasks()
        jobs.cleanUp()
        assertEquals(6, processed.get())
        assertTrue(history)
        assertTrue(routes)
        assertEquals(2, batches)
    }
}
