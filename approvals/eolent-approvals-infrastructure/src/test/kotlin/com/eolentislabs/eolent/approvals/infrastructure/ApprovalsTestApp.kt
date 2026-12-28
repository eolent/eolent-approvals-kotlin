package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import jakarta.persistence.EntityManager
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.nio.ByteBuffer
import java.time.Clock
import java.util.UUID

/** The application of the data tests: Boot's auto-configuration with Eolent's, the module's tables and store, on one real database. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class ApprovalsTestApp {
    @Bean
    open fun approvalsSchema(): ModuleSchema = ModuleSchema("approvals")

    @Bean
    open fun approvalsEvents(): EventEnvelopeFactory =
        EventEnvelopeFactory(ModuleSet.of(listOf(approvalsManifest())), UuidV7Generator(Clock.systemUTC()), Clock.systemUTC())

    @Bean
    open fun approvalsStores(em: EntityManager): ApprovalsStores = ApprovalsStores(em)

    @Bean
    open fun approvalsIds(): IdGenerator = UuidV7Generator(Clock.systemUTC())

    companion object {
        private const val MANIFEST = "../eolent-approvals-api/src/main/resources/META-INF/eolent/modules/approvals/module.json"

        /**
         * The module's manifest as these tests read it: the modules it depends on are not hosted here, and the three codes that
         * the PRD gives as 403 are 422 until a kernel that allows a module 403 is released.
         */
        fun approvalsManifest() =
            JsonMapper.builder().build().let { mapper ->
                val tree = mapper.readTree(File(MANIFEST).readText()) as ObjectNode
                tree.remove("dependencies")
                tree.get("errors").forEach { error ->
                    if (error.get("status").asInt() == 403) (error as ObjectNode).put("status", 422)
                }
                ManifestReader.read(mapper.writeValueAsString(tree), "approvals")
            }
    }
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7); one container for every test class. */
object ApprovalsDatabase {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    val isMySql: Boolean = image.startsWith("mysql:")

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> =
            when {
                image.startsWith("postgres:") -> PostgreSQLContainer(image)
                isMySql -> MySQLContainer(image)
                else -> error("Unknown database image $image")
            }
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.flyway.enabled") { "false" }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }

    /** A UUID as raw JDBC binds it: MySQL keeps UUIDs as binary(16), so the driver needs the bytes. */
    fun bind(uuid: UUID): Any =
        if (isMySql) {
            ByteBuffer
                .allocate(16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
        } else {
            uuid
        }
}
