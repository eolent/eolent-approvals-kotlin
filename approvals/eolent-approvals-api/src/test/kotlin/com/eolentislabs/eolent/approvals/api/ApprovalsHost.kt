package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition
import com.eolentislabs.eolent.approvals.contracts.ApproverRule
import com.eolentislabs.eolent.approvals.contracts.StepApprovers
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/** The host of the HTTP tests: Boot with every Eolent auto-configuration on the classpath (the platform modules, Parties and Approvals). */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class ApprovalsHost {
    /** One step, decided by any tenant administrator. */
    @Bean
    open fun purchaseFlow(): ApprovalFlow =
        ApprovalFlow("purchase", 1, listOf(ApprovalStepDefinition("Manager", StepApprovers.ofRoles("Tenant administrator"))))

    /** Two steps that both need everyone of the role. */
    @Bean
    open fun contractFlow(): ApprovalFlow =
        ApprovalFlow(
            "contract",
            1,
            listOf(
                ApprovalStepDefinition("Legal", StepApprovers.ofRoles("Tenant administrator"), ApproverRule.ALL),
                ApprovalStepDefinition("Board", StepApprovers.ofRoles("Tenant administrator")),
            ),
        )
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7). */
object ApprovalsDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> =
            when {
                image.startsWith("postgres:") -> PostgreSQLContainer(image)
                image.startsWith("mysql:") -> MySQLContainer(image)
                else -> error("Unknown database image $image")
            }
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
    }
}

/** The answer of a call: the status, the JSON body as a map, and the headers the tests look at. */
class Answer(
    val status: Int,
    val body: Map<*, *>,
    val etag: String?,
    val location: String?,
    val headers: org.springframework.http.HttpHeaders = org.springframework.http.HttpHeaders(),
) {
    fun headers(name: String): String? = headers.getFirst(name)

    val items: List<Map<*, *>> get() = (body["items"] as List<*>).map { it as Map<*, *> }
    val codes: List<String?> get() = (body["errors"] as? List<*>)?.map { (it as Map<*, *>)["code"] as String? }.orEmpty()
    val pointers: List<String?> get() = (body["errors"] as? List<*>)?.map { (it as Map<*, *>)["pointer"] as String? }.orEmpty()

    val code: String? get() = body["code"] as String?

    fun id(): String = body["id"] as String
}

/** The answer of a call that returns text. */
class Page(
    val status: Int,
    val body: String,
    val headers: HttpHeaders,
)

/** Calls the host as one principal. */
class PrincipalCaller(
    private val client: RestTestClient,
    private val token: String?,
) {
    fun call(
        method: String,
        uri: String,
        body: Any? = null,
        etag: String? = null,
        patch: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ): Answer {
        val spec =
            client
                .method(
                    org.springframework.http.HttpMethod
                        .valueOf(method),
                ).uri(uri)
        token?.let { spec.header(HttpHeaders.AUTHORIZATION, "Bearer $it") }
        etag?.let { spec.header(HttpHeaders.IF_MATCH, it) }
        headers.forEach { (name, value) -> spec.header(name, value) }
        val request =
            if (body !=
                null
            ) {
                spec
                    .contentType(
                        if (patch) MediaType.parseMediaType("application/merge-patch+json") else MediaType.APPLICATION_JSON,
                    ).body(body)
            } else {
                spec
            }
        val result = request.exchange().returnResult(Map::class.java)
        return Answer(
            result.status.value(),
            result.responseBody ?: emptyMap<Any, Any>(),
            result.responseHeaders.eTag,
            result.responseHeaders.location?.toString(),
            result.responseHeaders,
        )
    }

    fun get(uri: String) = call("GET", uri)

    /** A call whose answer is text (the printable page): the status, the body and the headers. */
    fun page(
        method: String,
        uri: String,
    ): Page {
        val spec =
            client
                .method(
                    org.springframework.http.HttpMethod
                        .valueOf(method),
                ).uri(uri)
        token?.let { spec.header(HttpHeaders.AUTHORIZATION, "Bearer $it") }
        val result = spec.exchange().returnResult(String::class.java)
        return Page(result.status.value(), result.responseBody.orEmpty(), result.responseHeaders)
    }

    fun post(
        uri: String,
        body: Any? = null,
        etag: String? = null,
    ) = call("POST", uri, body, etag)

    fun patch(
        uri: String,
        body: Any,
        etag: String?,
    ) = call("PATCH", uri, body, etag, patch = true)
}

object Principals {
    const val TENANT = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"

    /** Tenant administrators: they hold the role the flows name, and every permission. */
    const val APPROVER_ONE = "0192f000-0000-7000-8000-00000000000a"
    const val APPROVER_TWO = "0192f000-0000-7000-8000-00000000000b"

    /** Holds Approvals.Requests.Submit only. */
    const val REQUESTER = "0192f000-0000-7000-8000-00000000000c"

    /** Holds nothing. */
    const val OUTSIDER = "0192f000-0000-7000-8000-00000000000d"

    /** An agent acting for [APPROVER_ONE]: granted every Approvals permission, and still never decides. */
    const val AGENT = "0192f000-0000-7000-8000-00000000000e"

    fun token(
        tokens: OwnTokenIssuer,
        principal: String,
    ): String =
        tokens.issue(
            if (principal == AGENT) {
                Caller(PrincipalKind.AGENT, UUID.fromString(principal), UUID.fromString(TENANT), UUID.fromString(APPROVER_ONE))
            } else {
                Caller(PrincipalKind.USER, UUID.fromString(principal), UUID.fromString(TENANT))
            },
        )
}
