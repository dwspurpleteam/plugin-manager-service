package ru.itmo.pluginmanager.health

import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.withTimeoutOrNull
import org.jboss.logging.Logger
import ru.itmo.pluginmanager.config.PluginManagerConfig
import ru.itmo.pluginmanager.domain.validateHttpUrl
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

@ApplicationScoped
class HttpPluginHealthcheck(private val config: PluginManagerConfig) : PluginHealthcheck {
    private val logger = Logger.getLogger(javaClass)

    private val client = QuarkusRestClientBuilder.newBuilder().baseUri(URI("http://localhost"))
        .connectTimeout(config.http().connectTimeout().toMillis(), TimeUnit.MILLISECONDS)
        .readTimeout(config.health().timeout().toMillis(), TimeUnit.MILLISECONDS)
        .followRedirects(false).property("microprofile.rest.client.disable.default.mapper", true)
        .build(ProbeHttpEndpoint::class.java)

    @PreDestroy
    fun close() = client.close()

    override suspend fun check(url: String): Boolean {
        validateHttpUrl(url)
        return try {
            withTimeoutOrNull(config.health().timeout().toMillis().milliseconds) {
                client.probe(url).use { it.status == Response.Status.OK.statusCode }
            } ?: false
        } catch (exception: ProcessingException) {
            logger.errorf(exception, "Plugin status check failed: healthcheckUrl=%s", url)
            false
        } catch (exception: IOException) {
            logger.errorf(exception, "Plugin status check failed: healthcheckUrl=%s", url)
            false
        }
    }
}
