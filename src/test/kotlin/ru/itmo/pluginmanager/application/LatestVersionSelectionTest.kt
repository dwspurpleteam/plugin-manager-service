package ru.itmo.pluginmanager.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.itmo.pluginmanager.registry.PluginRegistry
import ru.itmo.pluginmanager.registry.RegistryPage
import ru.itmo.pluginmanager.registry.RegistryPlugin
import ru.itmo.pluginmanager.support.manifest
import ru.itmo.pluginmanager.support.policy

class LatestVersionSelectionTest {
    private val mapper = ObjectMapper().registerKotlinModule()
    private val schemas = object : ManifestSchemaService {
        override suspend fun register(schema: JsonNode) = error("Not used")
        override suspend fun validate(manifest: JsonNode) = Unit
    }

    private fun service(versions: List<String>, declaredLatest: String? = null): ConfigurationService {
        val registry = object : PluginRegistry {
            override suspend fun plugins(registryId: String, page: Int, limit: Int) = RegistryPage(
                listOf(RegistryPlugin("plugin", "Example", "Description", declaredLatest)),
                page,
                limit,
                1,
                1,
            )

            override suspend fun versions(registryId: String, pluginId: String) = versions

            override suspend fun manifest(registryId: String, pluginId: String, version: String): JsonNode =
                mapper.valueToTree(manifest(version))
        }
        return DefaultConfigurationService(
            policy(mapOf("plugin-manager.registries.local.url" to "http://localhost:1")),
            registry,
            schemas,
            mapper,
        )
    }

    @Test
    fun `semantic versions use semantic precedence`() = runBlocking {
        val service = service(listOf("1.10.0-beta.2", "1.10.0", "1.9.0"))
        assertEquals("1.10.0", service.resolve("plugin", null, "local").pluginVersion)
    }

    @Test
    fun `non semantic versions keep registry order`() = runBlocking {
        val service = service(listOf("1.10.0", "custom"))
        assertEquals("custom", service.resolve("plugin", null, "local").pluginVersion)
    }

    @Test
    fun `equal semantic precedence keeps the last registry entry`() = runBlocking {
        val service = service(listOf("1.10.0+build.1", "1.10.0+build.2"))
        assertEquals("1.10.0+build.2", service.resolve("plugin", null, "local").pluginVersion)
    }

    @Test
    fun `registry declared latest takes precedence`() = runBlocking {
        val service = service(listOf("1.10.0", "1.9.0"), "1.9.0")
        assertEquals("1.9.0", service.resolve("plugin", null, "local").pluginVersion)
    }
}
