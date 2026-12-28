package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.contracts.ApproverRule
import com.eolentislabs.eolent.approvals.contracts.DecisionPolicy
import com.eolentislabs.eolent.approvals.contracts.StepApprovers
import com.eolentislabs.eolent.approvals.contracts.SubmitApproval
import com.eolentislabs.eolent.approvals.domain.ApprovalAssignment
import com.eolentislabs.eolent.approvals.domain.ApprovalDecision
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.approvals.domain.ApprovalStep
import com.eolentislabs.eolent.approvals.domain.RequestStates
import com.eolentislabs.eolent.approvals.domain.StepStates
import com.eolentislabs.eolent.identity.contracts.PrincipalContact
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.localization.ModuleMessages
import com.eolentislabs.eolent.kernel.localization.ResourceFile
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.outbox.OutboxCollector
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

internal class TestClock(
    var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock =
        object : Clock() {
            override fun getZone(): ZoneId = zone ?: ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this@TestClock.withZone(zone)

            override fun instant(): Instant = now
        }

    override fun instant(): Instant = now
}

/** What the store keeps; a copy is what a use case gets, so a use case that fails leaves nothing behind in a snapshot. */
internal class MemoryApprovalStore : ApprovalStore {
    class State(
        val requests: MutableMap<UUID, ApprovalRequest> = mutableMapOf(),
        val steps: MutableList<ApprovalStep> = mutableListOf(),
        val assignments: MutableList<ApprovalAssignment> = mutableListOf(),
        val decisions: MutableList<ApprovalDecision> = mutableListOf(),
        val delegations: MutableMap<UUID, ApprovalDelegation> = mutableMapOf(),
    ) {
        fun copy() =
            State(
                requests.mapValuesTo(mutableMapOf()) { it.value.copy() },
                steps.mapTo(mutableListOf()) { it.copy() },
                assignments.mapTo(mutableListOf()) { it.copy() },
                decisions.toMutableList(),
                delegations.toMutableMap(),
            )
    }

    var state = State()
    private val loaded = mutableMapOf<UUID, String>()

    fun snapshot(): State = state.copy()

    fun restore(snapshot: State) {
        state = snapshot
    }

    override fun findRequest(id: UUID): ApprovalRequest? = state.requests[id]?.copy()?.also { loaded[id] = it.version }

    override fun findPending(marker: String): ApprovalRequest? =
        state.requests.values
            .firstOrNull { it.pendingMarker == marker }
            ?.copy()
            ?.also { loaded[it.id] = it.version }

    override fun add(request: ApprovalRequest) {
        if (state.requests.values.any { it.pendingMarker == request.pendingMarker }) {
            throw UniqueViolationException(
                "ux_approvals_request_pending",
            )
        }
        state.requests[request.id] = request.copy()
        loaded[request.id] = request.version
    }

    override fun add(step: ApprovalStep) {
        state.steps += step.copy()
    }

    override fun add(assignment: ApprovalAssignment) {
        if (state.assignments.any {
                it.requestId == assignment.requestId && it.stepIndex == assignment.stepIndex &&
                    it.principalId == assignment.principalId
            }
        ) {
            throw UniqueViolationException("ux_approvals_assignment")
        }
        state.assignments += assignment.copy()
    }

    override fun add(decision: ApprovalDecision) {
        if (state.decisions.any {
                it.requestId == decision.requestId && it.stepIndex == decision.stepIndex &&
                    it.decidedBy == decision.decidedBy
            }
        ) {
            throw UniqueViolationException("ux_approvals_decision")
        }
        state.decisions += decision
    }

    override fun add(delegation: ApprovalDelegation) {
        state.delegations[delegation.id] = delegation
    }

    override fun save(request: ApprovalRequest) {
        if (state.requests[request.id]?.version != loaded[request.id]) throw ConcurrencyConflictException()
        state.requests[request.id] = request.copy()
        loaded[request.id] = request.version
    }

    override fun save(step: ApprovalStep) {
        state.steps.removeIf { it.id == step.id }
        state.steps += step.copy()
    }

    override fun save(assignment: ApprovalAssignment) {
        state.assignments.removeIf { it.id == assignment.id }
        state.assignments += assignment.copy()
    }

    override fun remove(delegation: ApprovalDelegation) {
        state.delegations.remove(delegation.id)
    }

    override fun steps(requestId: UUID): List<ApprovalStep> =
        state.steps
            .filter {
                it.requestId == requestId
            }.sortedBy { it.index }
            .map { it.copy() }

    override fun assignments(requestId: UUID): List<ApprovalAssignment> =
        state.assignments
            .filter {
                it.requestId == requestId
            }.map { it.copy() }

    override fun decisions(requestId: UUID): List<ApprovalDecision> =
        state.decisions.filter { it.requestId == requestId }.sortedWith(compareBy({ it.decidedAt }, { it.id.toString() }))

    override fun findBySubject(
        module: String,
        entityType: String,
        entityId: String,
    ): List<ApprovalRequest> =
        state.requests.values
            .filter { it.subjectModule == module && it.subjectEntityType == entityType && it.subjectEntityId == entityId }
            .sortedWith(compareByDescending<ApprovalRequest> { it.createdAt }.thenByDescending { it.id.toString() })
            .map { it.copy().also { r -> loaded[r.id] = r.version } }

    private fun matching(filter: RequestFilter) =
        state.requests.values
            .filter { filter.state == null || it.state == filter.state }
            .filter { filter.flow == null || it.flow == filter.flow }
            .filter { filter.subjectModule == null || it.subjectModule == filter.subjectModule }
            .filter { filter.subjectEntityType == null || it.subjectEntityType == filter.subjectEntityType }
            .filter { filter.subjectEntityId == null || it.subjectEntityId == filter.subjectEntityId }
            .filter { filter.requestedBy == null || it.requestedBy == filter.requestedBy }
            .sortedWith(compareByDescending<ApprovalRequest> { it.createdAt }.thenByDescending { it.id.toString() })

    override fun list(
        filter: RequestFilter,
        limit: Int,
        after: RequestPosition?,
    ): RequestPage {
        val all =
            matching(filter).filter {
                after == null || it.createdAt < after.createdAt ||
                    (it.createdAt == after.createdAt && it.id.toString() < after.id.toString())
            }
        return RequestPage(all.take(limit).map { it.copy() }, all.size > limit)
    }

    override fun count(filter: RequestFilter): Int = matching(filter).size

    override fun inbox(
        principal: UUID,
        today: LocalDate,
    ): List<InboxEntry> {
        val delegators = activeDelegationsTo(principal, today)
        return state.requests.values.filter { it.state == RequestStates.PENDING }.sortedBy { it.createdAt }.flatMap { request ->
            val current = request.currentStep ?: return@flatMap emptyList()
            val step = state.steps.first { it.requestId == request.id && it.index == current }
            val waiting = state.assignments.filter { it.requestId == request.id && it.stepIndex == current && !it.approved }
            if (waiting.any { it.principalId == principal }) return@flatMap listOf(InboxEntry(request.copy(), step.copy(), null))
            waiting
                .firstOrNull { a -> delegators.any { it.delegatorId == a.principalId && it.covers(today, request.flow) } }
                ?.let { listOf(InboxEntry(request.copy(), step.copy(), it.principalId)) }
                .orEmpty()
        }
    }

    override fun activeDelegationsTo(
        delegateId: UUID,
        today: LocalDate,
    ): List<ApprovalDelegation> =
        state.delegations.values.filter {
            it.delegateId == delegateId && !today.isBefore(it.fromDate) &&
                !today.isAfter(it.toDate)
        }

    override fun delegations(
        delegator: UUID?,
        since: LocalDate,
    ): List<ApprovalDelegation> =
        state.delegations.values.filter {
            !it.toDate.isBefore(since) &&
                (delegator == null || it.delegatorId == delegator)
        }

    override fun findDelegation(id: UUID): ApprovalDelegation? = state.delegations[id]

    override fun dueSteps(
        now: Instant,
        max: Int,
    ): List<ApprovalStep> =
        state.steps
            .filter { it.state == StepStates.CURRENT }
            .filter {
                (it.nextReminderAt != null && it.nextReminderAt!! <= now) ||
                    (it.escalates && it.escalatedAt == null && it.dueAt != null && it.dueAt!! <= now)
            }.sortedWith(compareBy({ it.dueAt == null }, { it.dueAt }, { it.id.toString() }))
            .take(max)
            .map { it.copy() }
}

private fun ApprovalRequest.copy(): ApprovalRequest {
    val c = ApprovalRequest(id, createdAt)
    c.flow = flow
    c.flowVersion = flowVersion
    c.flowSnapshot = flowSnapshot
    c.subjectModule = subjectModule
    c.subjectEntityType = subjectEntityType
    c.subjectEntityId = subjectEntityId
    c.title = title
    c.link = link
    c.dataJson = dataJson
    c.requestedBy = requestedBy
    c.submittedByAgent = submittedByAgent
    c.idempotencyKey = idempotencyKey
    c.state = state
    c.currentStep = currentStep
    c.pendingMarker = pendingMarker
    c.cancelReason = cancelReason
    c.decidedAt = decidedAt
    c.version = version
    c.updatedAt = updatedAt
    return c
}

private fun ApprovalStep.copy(): ApprovalStep {
    val c = ApprovalStep(id, requestId, index, name)
    c.state = state
    c.dueAt = dueAt
    c.startedAt = startedAt
    c.nextReminderAt = nextReminderAt
    c.remindersSent = remindersSent
    c.escalatedAt = escalatedAt
    c.escalates = escalates
    return c
}

private fun ApprovalAssignment.copy(): ApprovalAssignment =
    ApprovalAssignment(id, requestId, stepIndex, principalId, source).also {
        it.approved =
            approved
    }

internal class FakeDirectory : PrincipalDirectory {
    val contacts = mutableMapOf<UUID, PrincipalContact>()
    val holders = mutableMapOf<String, MutableList<UUID>>()

    fun person(
        email: String? = null,
        vararg roles: String,
    ): UUID {
        val id = UUID.randomUUID()
        contacts[id] = PrincipalContact(id, email ?: "p-${id.toString().take(8)}@example.com", "Person")
        roles.forEach { holders.getOrPut(it) { mutableListOf() } += id }
        return id
    }

    fun disable(id: UUID) {
        contacts.remove(id)
    }

    override fun roleHolderIds(roleName: String): List<UUID> = holders[roleName].orEmpty().filter { it in contacts }

    override fun contacts(ids: Collection<UUID>): List<PrincipalContact> = ids.mapNotNull { contacts[it] }
}

internal class RecordingMail : MailSender {
    val queued = mutableListOf<MailMessage>()

    /** Makes the queueing of a message fail, to see that one step failing does not hold back the others. */
    var failWhen: (MailMessage) -> Boolean = { false }

    override fun queue(message: MailMessage): MailQueueResult {
        check(!failWhen(message)) { "the mail queue refused the message" }
        message.validate()
        if (queued.any { it.key == message.key }) return MailQueueResult.ALREADY_QUEUED
        queued += message
        return MailQueueResult.QUEUED
    }
}

/** The harness: the module's use cases over in-memory fakes, in one tenant. */
internal class Harness(
    flows: List<ApprovalFlow> = listOf(PURCHASE),
    policies: List<DecisionPolicy> = emptyList(),
) {
    val tenant: UUID = UUID.randomUUID()
    val clock = TestClock(Instant.parse("2026-12-14T09:00:00Z")) // a Monday
    val store = MemoryApprovalStore()
    val directory = FakeDirectory()
    val mail = RecordingMail()
    val events = mutableListOf<EventEnvelope>()
    private val ids = UuidV7Generator(clock)
    private val mapper = JsonMapper.builder().build()
    private val modules = ModuleSet.of(listOf(approvalsManifest(), testManifest()))
    val settings = Settings(modules, InMemorySettingStore(clock), clock)
    private val factory = EventEnvelopeFactory(modules, ids, clock)
    private val localizer = MessageLocalizer(listOf(ModuleMessages("Approvals", "en", listOf(messages()))))
    private val resolver = ApproverResolver(directory, settings)
    private val notifier = ApprovalNotifier(mail, directory, localizer, DefaultCultures.ENGLISH, settings)
    val unit = MemoryUnit()
    var registry = FlowRegistry(flows)
    var service = build(policies)

    fun build(policies: List<DecisionPolicy> = emptyList()) =
        ApprovalService(store, registry, resolver, notifier, directory, settings, WEEKDAYS, unit, ids, clock, ApprovalsOptions(), policies)

    inner class MemoryUnit : UnitOfWork {
        override fun <T> run(work: (Outbox) -> T): T {
            val snapshot = store.snapshot()
            val mark = mail.queued.size
            val outbox = OutboxCollector(factory, ids)
            try {
                return work(outbox).also { events += outbox.pending }
            } catch (failure: Throwable) {
                store.restore(snapshot)
                while (mail.queued.size > mark) mail.queued.removeLast()
                throw failure
            }
        }

        override fun <T> runSerializable(work: (Outbox) -> T): T = run(work)

        override fun <T> runRetryingConflicts(work: (Outbox) -> T): T = run(work)
    }

    fun person(
        vararg roles: String,
        email: String? = null,
    ): UUID = directory.person(email, *roles)

    fun user(id: UUID) = Caller(PrincipalKind.USER, id, tenant)

    fun agent(
        id: UUID,
        forUser: UUID,
    ) = Caller(PrincipalKind.AGENT, id, tenant, forUser)

    fun <T> asCaller(
        caller: Caller,
        block: () -> T,
    ): T = TenantContext.run(tenant, caller, block)

    fun <T> `as`(
        person: UUID,
        block: () -> T,
    ): T = asCaller(user(person), block)

    fun set(
        name: String,
        value: String,
    ) = settings.set(name, SettingLevel.TENANT, ManifestValue.Text(value), SettingContext(tenant))

    fun eventsOf(type: String) = events.filter { it.type == type }

    fun submit(
        requester: UUID,
        flow: String = "purchase-request",
        entityId: String = "42",
        data: JsonNode? = null,
        key: String? = null,
    ) = `as`(requester) {
        service.submitAndCommit(
            SubmitApproval(
                flow,
                ApprovalSubject("purchasing", "PurchaseRequest", entityId, "Laptop for Ann", "/purchase-requests/$entityId"),
                data,
                key,
            ),
        )
    }

    fun decide(
        person: UUID,
        requestId: UUID,
        step: Int,
        outcome: String = "approve",
        comment: String? = null,
    ) = `as`(person) { service.decide(requestId, DecideRequest(step, outcome, comment)) }

    fun json(text: String): ObjectNode = mapper.readTree(text) as ObjectNode

    fun tree(text: String): JsonNode = mapper.readTree(text)

    private fun approvalsManifest() =
        File(root(), "approvals/eolent-approvals-api/src/main/resources/META-INF/eolent/modules/approvals/module.json").readText().let {
            // The identity, settings and jobs modules are not part of these unit tests.
            val tree = mapper.readTree(it) as ObjectNode
            tree.remove("dependencies")
            // The kernel's manifest check allows a module code only with 400, 409 or 422 (hub spec/error-format.md section 2),
            // while the PRD (D5, D6) and the .NET manifest declare these two with 403. The service answers 422 until the hub
            // settles it, and this test copy declares them so that the manifest loads.
            tree.get("errors").forEach { error ->
                if (error.get("status").asInt() == 403) (error as ObjectNode).put("status", 422)
            }
            ManifestReader.read(mapper.writeValueAsString(tree), "approvals")
        }

    private fun testManifest() =
        ManifestReader.read(
            """
            { "manifestVersion": "0.2", "name": "tester", "version": "1.0.0",
              "settings": [ { "name": "Tester.Finance", "valueType": "string", "default": "", "scope": "tenant" } ] }
            """,
            "tester",
        )

    private fun messages() =
        ResourceFile.read(
            File(root(), "approvals/eolent-approvals-api/src/main/resources/META-INF/eolent/modules/approvals/i18n/en.json").readText(),
            "en",
            "en.json",
        )

    private fun root(): File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    companion object {
        /** Monday to Friday, every day. */
        val WEEKDAYS = WorkingDays { _, date -> date.dayOfWeek.value <= 5 }

        /** Two steps: a manager (any of the role Manager), then finance (named users, all of them, a deadline, reminders, escalation). */
        val PURCHASE =
            ApprovalFlow(
                "purchase-request",
                1,
                listOf(
                    ApprovalStepDefinition("manager", StepApprovers.ofRoles("Manager")),
                    ApprovalStepDefinition(
                        "finance",
                        StepApprovers.ofNamedUsers("Tester.Finance"),
                        ApproverRule.ALL,
                        deadlineWorkingDays = 3,
                        remindBefore = Duration.ofDays(1),
                        remindEvery = Duration.ofHours(6),
                        escalation = StepApprovers.ofRoles("Director"),
                    ),
                ),
            )

        fun single(
            name: String = "purchase-request",
            rule: ApproverRule = ApproverRule.ANY,
            skipWhen: ((JsonNode) -> Boolean)? = null,
        ) = ApprovalFlow(name, 1, listOf(ApprovalStepDefinition("manager", StepApprovers.ofRoles("Manager"), rule, skipWhen)))
    }
}
