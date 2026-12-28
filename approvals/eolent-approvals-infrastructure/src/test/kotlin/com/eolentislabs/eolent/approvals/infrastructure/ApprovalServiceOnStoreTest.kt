package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.approvals.application.ApprovalNotifier
import com.eolentislabs.eolent.approvals.application.ApprovalService
import com.eolentislabs.eolent.approvals.application.ApproverResolver
import com.eolentislabs.eolent.approvals.application.DecideRequest
import com.eolentislabs.eolent.approvals.application.FlowRegistry
import com.eolentislabs.eolent.approvals.application.WorkingDays
import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalState
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.contracts.ApproverRule
import com.eolentislabs.eolent.approvals.contracts.StepApprovers
import com.eolentislabs.eolent.approvals.contracts.SubmitApproval
import com.eolentislabs.eolent.identity.contracts.PrincipalContact
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.localization.ModuleMessages
import com.eolentislabs.eolent.kernel.localization.ResourceFile
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.File
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The use cases of the module on the real store: the order of the writes, the foreign keys, and the race of two deciders. */
@SpringBootTest(classes = [ApprovalsTestApp::class])
class ApprovalServiceOnStoreTest
    @Autowired
    constructor(
        stores: ApprovalsStores,
        private val unit: UnitOfWork,
        ids: IdGenerator,
        private val jdbc: JdbcTemplate,
    ) {
        private val tenant = UUID.randomUUID()
        private val clock = Clock.systemUTC()
        private val people = mutableMapOf<UUID, PrincipalContact>()
        private val managers = mutableListOf<UUID>()
        private val mail = mutableListOf<MailMessage>()
        private val modules = ModuleSet.of(listOf(ApprovalsTestApp.approvalsManifest()))
        private val service: ApprovalService

        init {
            val directory =
                object : PrincipalDirectory {
                    override fun roleHolderIds(roleName: String): List<UUID> = if (roleName == "Manager") managers.toList() else emptyList()

                    override fun contacts(ids: Collection<UUID>): List<PrincipalContact> = ids.mapNotNull { people[it] }
                }
            val sender =
                object : MailSender {
                    override fun queue(message: MailMessage): MailQueueResult {
                        mail += message
                        return MailQueueResult.QUEUED
                    }
                }
            val settings = Settings(modules, InMemorySettingStore(clock), clock)
            val messages =
                ResourceFile.read(File(MESSAGES).readText(), "en", "en.json")
            val notifier =
                ApprovalNotifier(
                    sender,
                    directory,
                    MessageLocalizer(listOf(ModuleMessages("Approvals", "en", listOf(messages)))),
                    DefaultCultures.ENGLISH,
                    settings,
                )
            val flows = FlowRegistry(listOf(FLOW))
            service =
                ApprovalService(
                    stores.approvals,
                    flows,
                    ApproverResolver(directory, settings),
                    notifier,
                    directory,
                    settings,
                    WorkingDays { _, date -> date.dayOfWeek.value <= 5 },
                    unit,
                    ids,
                    clock,
                )
        }

        companion object {
            private const val MANIFEST = "../eolent-approvals-api/src/main/resources/META-INF/eolent/modules/approvals/module.json"
            private const val MESSAGES = "../eolent-approvals-api/src/main/resources/META-INF/eolent/modules/approvals/i18n/en.json"
            private val FLOW =
                ApprovalFlow(
                    "purchase-request",
                    1,
                    listOf(
                        ApprovalStepDefinition("manager", StepApprovers.ofRoles("Manager")),
                        ApprovalStepDefinition("second", StepApprovers.ofRoles("Manager"), ApproverRule.ALL),
                    ),
                )

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ApprovalsDatabase.register(registry)
        }

        @BeforeEach
        fun clear() {
            listOf("approvals_decisions", "approvals_assignments", "approvals_steps", "approvals_requests", "approvals_delegations")
                .forEach { jdbc.update("delete from $it") }
            people.clear()
            managers.clear()
            mail.clear()
        }

        private fun person(manager: Boolean = false): UUID {
            val id = UUID.randomUUID()
            people[id] = PrincipalContact(id, "p-${id.toString().take(8)}@example.com", "Person")
            if (manager) managers += id
            return id
        }

        private fun <T> asPerson(
            id: UUID,
            block: () -> T,
        ): T = TenantContext.run(tenant, Caller(PrincipalKind.USER, id, tenant), block)

        private fun submit(
            requester: UUID,
            entityId: String = "42",
        ) = asPerson(requester) {
            service.submitAndCommit(
                SubmitApproval(
                    FLOW.name,
                    ApprovalSubject("purchasing", "PurchaseRequest", entityId, "Laptop", "/purchase-requests/$entityId"),
                    null,
                    null,
                ),
            )
        }

        @Test
        @Trait("requirement", "D2")
        fun `a request goes through its two steps on the real store, with the people mailed`() {
            val ann = person()
            val boss = person(manager = true)
            val view = submit(ann)
            assertEquals(ApprovalState.PENDING, view.state)
            assertEquals(1, mail.size)
            val afterFirst = asPerson(boss) { service.decide(view.id, DecideRequest(0, "approve", null)) }
            assertEquals(1, afterFirst.currentStep)
            val done = asPerson(boss) { service.decide(view.id, DecideRequest(1, "approve", "fine")) }
            assertEquals(ApprovalState.APPROVED, done.state)
            assertEquals(2, done.decisions.size)
            asPerson(ann) {
                assertEquals(ApprovalState.APPROVED, service.get(view.id, false).state)
                assertEquals(
                    1,
                    service
                        .forSubject(
                            ApprovalSubject("purchasing", "PurchaseRequest", "42", "", null).let {
                                com.eolentislabs.eolent.approvals.contracts
                                    .ApprovalSubjectKey(it.module, it.entityType, it.entityId)
                            },
                        ).size,
                )
            }
            asPerson(boss) { assertEquals(0, service.inbox().size) }
        }

        @Test
        @Trait("requirement", "S2")
        fun `a second submit for a subject that has a pending request is a 409 that names the first`() {
            val ann = person()
            person(manager = true)
            val first = submit(ann)
            val refused = kotlin.runCatching { submit(ann) }.exceptionOrNull()
            assertTrue(refused is ModuleException, refused.toString())
            assertEquals(409, refused.type.status)
            assertEquals(first.id, refused.arguments["requestId"])
        }

        @Test
        @Trait("requirement", "X2")
        fun `two managers deciding the same step at once, one moves it and the other gets a 409`() {
            val ann = person()
            val one = person(manager = true)
            val two = person(manager = true)
            val view = submit(ann)
            val ready = CountDownLatch(2)
            val pool = Executors.newFixedThreadPool(2)

            fun decider(who: UUID) =
                pool.submit<Result<*>> {
                    ready.countDown()
                    ready.await(10, TimeUnit.SECONDS)
                    kotlin.runCatching { asPerson(who) { service.decide(view.id, DecideRequest(0, "approve", null)) } }
                }
            val results = listOf(decider(one), decider(two)).map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(1, results.count { it.isSuccess }, results.toString())
            val loser = results.single { it.isFailure }.exceptionOrNull()
            assertTrue(loser is ModuleException && loser.type.status == 409, loser.toString())
            asPerson(ann) { assertEquals(1, service.get(view.id, false).decisions.size) }
        }

        @Test
        @Trait("requirement", "D5")
        fun `the shipped manifest declares the refusals 403 and the tests read them 422 until the kernel allows a module 403`() {
            val shipped =
                tools.jackson.databind.json.JsonMapper
                    .builder()
                    .build()
                    .readTree(File(MANIFEST).readText())
            val codes = shipped.get("errors").filter { it.get("status").asInt() == 403 }.map { it.get("code").asString() }
            assertEquals(listOf("Approvals.Requests.OwnRequest", "Approvals.AgentsCannotDecide"), codes)
            // When the kernel of eolent-kotlin#253 is the one this builds on, ApprovalsTestApp stops rewriting these and so does this test.
            assertTrue(
                ApprovalsTestApp
                    .approvalsManifest()
                    .errors
                    .filter { it.code.startsWith("Approvals.") }
                    .none { it.status == 403 },
            )
        }
    }
