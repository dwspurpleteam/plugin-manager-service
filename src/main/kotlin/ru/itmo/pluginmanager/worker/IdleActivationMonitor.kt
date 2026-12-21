package ru.itmo.pluginmanager.worker

import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jboss.logging.Logger
import ru.itmo.pluginmanager.config.PluginManagerConfig
import ru.itmo.pluginmanager.persistence.ActivationActivity
import ru.itmo.pluginmanager.persistence.IdleActivationStore
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Singleton
class IdleActivationMonitor(
    private val store: IdleActivationStore,
    private val activity: ActivationActivity,
    private val config: PluginManagerConfig,
    private val clock: Clock,
) {
    private val logger = Logger.getLogger(javaClass)
    private var initialized = false

    suspend fun checkIdle() {
        if (!initialized) {
            store.loadActivity().forEach { (id, at) -> activity.record(id, at) }
            initialized = true
        }
        val cutoff = clock.instant().minus(config.activation().idleTimeout())
        activity.expired(cutoff).entries.chunked(config.activation().concurrency()).forEach { batch ->
            coroutineScope {
                batch.forEach { (id, observed) ->
                    launch { checkActivation(id, observed, cutoff) }
                }
            }
        }
    }

    private suspend fun checkActivation(id: UUID, observed: Instant, cutoff: Instant) {
        try {
            val latest = store.deactivateIfIdle(id, cutoff)
            if (latest == null) activity.remove(id, observed) else activity.record(id, latest)
        } catch (exception: CancellationException) {
            throw exception
        } catch (
            @Suppress("TooGenericExceptionCaught") exception: Exception,
        ) {
            logger.errorf(exception, "Idle deactivation failed: activationId=%s", id)
        }
    }
}
