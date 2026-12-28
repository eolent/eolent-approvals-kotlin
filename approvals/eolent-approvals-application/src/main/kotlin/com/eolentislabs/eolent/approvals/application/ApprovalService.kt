package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalDecisionView
import com.eolentislabs.eolent.approvals.contracts.ApprovalEventSubject
import com.eolentislabs.eolent.approvals.contracts.ApprovalEvents
import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalRequestView
import com.eolentislabs.eolent.approvals.contracts.ApprovalState
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepView
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubjectKey
import com.eolentislabs.eolent.approvals.contracts.Approvals
import com.eolentislabs.eolent.approvals.contracts.DecisionContext
import com.eolentislabs.eolent.approvals.contracts.DecisionPolicy
import com.eolentislabs.eolent.approvals.contracts.RequestApprovedData
import com.eolentislabs.eolent.approvals.contracts.RequestCancelledData
import com.eolentislabs.eolent.approvals.contracts.RequestRejectedData
import com.eolentislabs.eolent.approvals.contracts.RequestSubmittedData
import com.eolentislabs.eolent.approvals.contracts.RequestWithdrawnData
import com.eolentislabs.eolent.approvals.contracts.StepDecidedData
import com.eolentislabs.eolent.approvals.contracts.StepEscalatedData
import com.eolentislabs.eolent.approvals.contracts.SubmitApproval
import com.eolentislabs.eolent.approvals.domain.ApprovalAssignment
import com.eolentislabs.eolent.approvals.domain.ApprovalDecision
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.approvals.domain.ApprovalStep
import com.eolentislabs.eolent.approvals.domain.AssigneeSources
import com.eolentislabs.eolent.approvals.domain.Outcomes
import com.eolentislabs.eolent.approvals.domain.RequestStates
import com.eolentislabs.eolent.approvals.domain.StepRules
import com.eolentislabs.eolent.approvals.domain.StepStates
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What a person decides (PRD D1): the index of the step the person means (D2), `approve` or `reject`, and a comment. */
public data class DecideRequest(
    val step: Int,
    val outcome: String,
    val comment: String?,
)

/** A row of "My approvals": [onBehalfOf] is the person the caller decides for as a delegate, or null. */
public data class InboxItem(
    val requestId: UUID,
    val flow: String,
    val subject: ApprovalSubject,
    val requestedBy: UUID,
    val stepIndex: Int,
    val stepName: String,
    val dueAt: Instant?,
    val onBehalfOf: UUID?,
    val createdAt: Instant,
)

/** A page of requests. */
public data class RequestList(
    val items: List<ApprovalRequestView>,
    val hasMore: Boolean,
)

/**
 * The use cases of the module: submit, decide, withdraw, cancel, delegation, and the reminders and escalations of the job.
 * The contract methods ([Approvals]) run in the caller's unit of work; the others begin their own.
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // The aggregate's use cases in one class, as in the PRD.
public class ApprovalService(
    private val store: ApprovalStore,
    private val flows: FlowRegistry,
    private val resolver: ApproverResolver,
    private val notifier: ApprovalNotifier,
    private val directory: PrincipalDirectory,
    private val settings: Settings,
    private val workingDays: WorkingDays,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val options: ApprovalsOptions = ApprovalsOptions(),
    private val policies: List<DecisionPolicy> = emptyList(),
    private val audit: AuditTrail? = null,
) : Approvals {
    // The three refusals that the PRD gives as `403` (D5 own request, D6 agents, D8 a policy) are answered `422` here: the
    // kernel allows a module code only with 400, 409 or 422 (hub spec/error-format.md section 2). Until the hub settles
    // the difference with the PRD and eolent-dotnet, which answer 403, this is the one place that says so.

    // ----- submitting

    override fun submit(
        outbox: Outbox,
        request: SubmitApproval,
    ): ApprovalRequestView {
        val (requestedBy, agent) = requester()
        val flow = flows.find(request.flow) ?: refuse(ApprovalErrors.UNKNOWN_FLOW, STATUS_UNPROCESSABLE, mapOf("flow" to request.flow))
        validate(request)
        val subject = request.subject
        val marker = ApprovalRequest.markerFor(flow.name, subject.module, subject.entityType, subject.entityId)
        store.findPending(marker)?.let { existing ->
            if (request.idempotencyKey != null && existing.idempotencyKey == request.idempotencyKey) return view(existing)
            refuse(ApprovalErrors.ALREADY_PENDING, STATUS_CONFLICT, mapOf("requestId" to existing.id))
        }
        val now = clock.instant()
        val snapshot = FlowRegistry.snapshot(flow)
        val entity = ApprovalRequest(ids.next(), now)
        entity.flow = flow.name
        entity.flowVersion = flow.version
        entity.flowSnapshot = FlowRegistry.write(snapshot)
        entity.subjectModule = subject.module
        entity.subjectEntityType = subject.entityType
        entity.subjectEntityId = subject.entityId
        entity.title = subject.title
        entity.link = subject.link
        val data = request.data?.takeIf { it.isObject }
        entity.dataJson = data?.toString()
        entity.requestedBy = requestedBy
        entity.submittedByAgent = agent
        entity.idempotencyKey = request.idempotencyKey
        entity.pendingMarker = marker
        entity.version = newVersion()
        val skipData = data ?: JsonNodeFactory.instance.objectNode()
        val steps =
            flow.steps.mapIndexed { i, definition ->
                ApprovalStep(ids.next(), entity.id, i, definition.name).also {
                    if (definition.skipWhen?.invoke(skipData) == true) it.state = StepStates.SKIPPED
                }
            }
        audit?.recordAction(outbox, MODULE, REQUEST_ENTITY, entity.id.toString(), "submit")
        val first = steps.indexOfFirst { it.state == StepStates.WAITING }
        if (first < 0) {
            // Every step was skipped: the request is approved at once, with no decision (PRD S3).
            finish(entity, steps, RequestStates.APPROVED, now)
            persist(entity, steps, emptyList())
            publishSubmitted(outbox, entity, null, 0)
            outbox.publish(
                ApprovalEvents.REQUEST_APPROVED,
                RequestApprovedData(entity.id, entity.flow, entity.flowVersion, eventSubject(entity), entity.requestedBy, now),
                entity.id.toString(),
            )
            notifier.send(MailKind.APPROVED, entity, null, 0, 0, listOf(entity.requestedBy), null, null)
            return view(entity)
        }
        val assignments = activate(entity, steps, snapshot, first, now)
        persist(entity, steps, assignments)
        publishSubmitted(outbox, entity, steps[first], assignments.size)
        notifier.send(
            MailKind.STEP_STARTED,
            entity,
            steps[first].name,
            first,
            0,
            assignments.map { it.principalId },
            null,
            steps[first].dueAt,
        )
        return view(entity)
    }

    /**
     * Submits in a unit of work of its own (the endpoint's version). A race on the one-pending-request index is repeated
     * once, so the repeat finds the winner; a second loss is `409 AlreadyPending`.
     */
    public fun submitAndCommit(request: SubmitApproval): ApprovalRequestView {
        var attempt = 1
        while (true) {
            try {
                return unit.runSerializable { submit(it, request) }
            } catch (_: UniqueViolationException) {
                if (attempt >=
                    RACE_ATTEMPTS
                ) {
                    refuse(ApprovalErrors.ALREADY_PENDING, STATUS_CONFLICT, mapOf("requestId" to winnerOf(request)))
                }
                attempt++
            }
        }
    }

    // The pending request that won a race, found in a fresh unit of work (the lost one was rolled back); null if it is gone.
    private fun winnerOf(request: SubmitApproval): UUID? {
        val s = request.subject
        val marker = ApprovalRequest.markerFor(request.flow, s.module, s.entityType, s.entityId)
        return unit.run { store.findPending(marker)?.id }
    }

    // ----- deciding

    /** Records a decision of the calling person and moves the request on (PRD D1 to D8). Begins its own unit of work. */
    public fun decide(
        requestId: UUID,
        decision: DecideRequest,
    ): ApprovalRequestView =
        try {
            unit.runSerializable { outbox -> decideIn(outbox, requestId, decision) }
        } catch (_: ConcurrencyConflictException) {
            // Another decision moved the request in the meantime (PRD X2).
            refuse(ApprovalErrors.STEP_CHANGED, STATUS_CONFLICT)
        } catch (_: UniqueViolationException) {
            refuse(ApprovalErrors.ALREADY_DECIDED, STATUS_CONFLICT)
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // The steps of PRD D1 to D8 in order.
    private fun decideIn(
        outbox: Outbox,
        requestId: UUID,
        decision: DecideRequest,
    ): ApprovalRequestView {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        // Only a person decides (hub ADR 0008, PRD D6), whatever the agent is granted.
        if (caller.kind == PrincipalKind.AGENT) refuse(ApprovalErrors.AGENTS_CANNOT_DECIDE, STATUS_UNPROCESSABLE)
        if (caller.kind != PrincipalKind.USER) forbidden()
        val request = store.findRequest(requestId) ?: forbidden()
        val steps = store.steps(request.id)
        val assignments = store.assignments(request.id)
        val today = today()
        val delegators = delegatorsOf(caller.id, request.flow, today)
        val participant =
            request.requestedBy == caller.id || assignments.any { it.principalId == caller.id || it.principalId in delegators }
        if (!participant) forbidden()
        val current = request.currentStep
        if (request.state != RequestStates.PENDING || current == null) refuse(ApprovalErrors.NOT_PENDING, STATUS_CONFLICT)
        if (decision.step != current) refuse(ApprovalErrors.STEP_CHANGED, STATUS_CONFLICT)
        val comment = decision.comment?.trim()?.takeIf { it.isNotEmpty() }
        checkDecision(decision.outcome, comment)
        val stepAssignments = assignments.filter { it.stepIndex == current }
        val own = stepAssignments.firstOrNull { it.principalId == caller.id }
        val actingFor =
            if (own != null) {
                null
            } else {
                val forDelegators = stepAssignments.filter { it.principalId in delegators }
                forDelegators.firstOrNull { !it.approved } ?: forDelegators.firstOrNull() ?: forbidden()
            }
        if (request.requestedBy == caller.id && !selfApprovalAllowed(request.flow)) refuse(ApprovalErrors.OWN_REQUEST, STATUS_UNPROCESSABLE)
        val decisions = store.decisions(request.id)
        if (decisions.any { it.stepIndex == current && it.decidedBy == caller.id } || actingFor?.approved == true ||
            own?.approved == true
        ) {
            refuse(ApprovalErrors.ALREADY_DECIDED, STATUS_CONFLICT)
        }
        val onBehalfOf = actingFor?.principalId
        val outcome = decision.outcome
        val before = view(request)
        for (policy in policies) {
            policy
                .check(
                    DecisionContext(before, current, caller.id, onBehalfOf, outcome, comment),
                )?.let { refuse(it, STATUS_UNPROCESSABLE) }
        }
        val now = clock.instant()
        val record = ApprovalDecision(ids.next(), request.id, current, caller.id, onBehalfOf, outcome, comment, now)
        store.add(record)
        val step = steps[current]
        outbox.publish(
            ApprovalEvents.STEP_DECIDED,
            StepDecidedData(
                request.id,
                request.flow,
                request.flowVersion,
                eventSubject(request),
                request.requestedBy,
                step.name,
                record.id,
                caller.id,
                onBehalfOf,
                outcome,
                comment,
            ),
            request.id.toString(),
        )
        request.updatedAt = now
        val snapshot = FlowRegistry.read(request.flowSnapshot)
        if (outcome == Outcomes.REJECT) {
            step.state = StepStates.REJECTED
            finish(request, steps, RequestStates.REJECTED, now)
            outbox.publish(
                ApprovalEvents.REQUEST_REJECTED,
                RequestRejectedData(
                    request.id,
                    request.flow,
                    request.flowVersion,
                    eventSubject(request),
                    request.requestedBy,
                    now,
                    step.name,
                    caller.id,
                    comment,
                ),
                request.id.toString(),
            )
            notifier.send(MailKind.REJECTED, request, step.name, current, 0, listOf(request.requestedBy), comment, null)
        } else {
            val deciding = (actingFor ?: own)!!
            deciding.approved = true
            store.save(deciding)
            if (StepRules.isApproved(snapshot.steps[current].rule, stepAssignments)) {
                step.state = StepStates.APPROVED
                val next = steps.indexOfFirst { it.index > current && it.state == StepStates.WAITING }
                if (next >= 0) {
                    val added = activate(request, steps, snapshot, next, now)
                    added.forEach { store.add(it) }
                    notifier.send(
                        MailKind.STEP_STARTED,
                        request,
                        steps[next].name,
                        next,
                        0,
                        added.map { it.principalId },
                        null,
                        steps[next].dueAt,
                    )
                } else {
                    finish(request, steps, RequestStates.APPROVED, now)
                    outbox.publish(
                        ApprovalEvents.REQUEST_APPROVED,
                        RequestApprovedData(request.id, request.flow, request.flowVersion, eventSubject(request), request.requestedBy, now),
                        request.id.toString(),
                    )
                    notifier.send(MailKind.APPROVED, request, null, current, 0, listOf(request.requestedBy), null, null)
                }
            }
        }
        steps.forEach { store.save(it) }
        request.version = newVersion()
        store.save(request)
        return view(request)
    }

    // ----- withdrawing and cancelling

    override fun withdraw(
        outbox: Outbox,
        requestId: UUID,
    ) {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        val request = store.findRequest(requestId) ?: notFound()
        val isRequester =
            request.requestedBy == caller.id || (caller.kind == PrincipalKind.AGENT && caller.onBehalfOf == request.requestedBy)
        if (!isRequester) forbidden()
        if (request.state == RequestStates.WITHDRAWN) return
        if (request.state != RequestStates.PENDING) refuse(ApprovalErrors.NOT_PENDING, STATUS_CONFLICT)
        val now = clock.instant()
        val steps = store.steps(request.id)
        finish(request, steps, RequestStates.WITHDRAWN, now)
        saveEnded(request, steps)
        audit?.recordAction(outbox, MODULE, REQUEST_ENTITY, request.id.toString(), "withdraw")
        outbox.publish(
            ApprovalEvents.REQUEST_WITHDRAWN,
            RequestWithdrawnData(request.id, request.flow, request.flowVersion, eventSubject(request), request.requestedBy, caller.id),
            request.id.toString(),
        )
        notifier.send(MailKind.WITHDRAWN, request, null, 0, 0, listOf(request.requestedBy), null, null)
    }

    /** Withdraws in a unit of work of its own (the endpoint's version). */
    public fun withdrawAndCommit(requestId: UUID) {
        commitMapped { unit.runSerializable { withdraw(it, requestId) } }
    }

    override fun cancel(
        outbox: Outbox,
        subject: ApprovalSubjectKey,
        reasonCode: String,
    ): Int {
        if (reasonCode.isEmpty() || reasonCode.length > MAX_REASON || !reasonCode.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
            Violations().also { it.invalid("reasonCode") }.throwIfAny()
        }
        val now = clock.instant()
        var cancelled = 0
        for (request in store
            .findBySubject(
                subject.module,
                subject.entityType,
                subject.entityId,
            ).filter { it.state == RequestStates.PENDING }) {
            val steps = store.steps(request.id)
            finish(request, steps, RequestStates.CANCELLED, now)
            request.cancelReason = reasonCode
            saveEnded(request, steps)
            audit?.recordAction(outbox, MODULE, REQUEST_ENTITY, request.id.toString(), "cancel")
            outbox.publish(
                ApprovalEvents.REQUEST_CANCELLED,
                RequestCancelledData(request.id, request.flow, request.flowVersion, eventSubject(request), request.requestedBy, reasonCode),
                request.id.toString(),
            )
            notifier.send(MailKind.CANCELLED, request, null, 0, 0, listOf(request.requestedBy), null, null)
            cancelled++
        }
        return cancelled
    }

    // ----- reading

    override fun forSubject(subject: ApprovalSubjectKey): List<ApprovalRequestView> =
        store.findBySubject(subject.module, subject.entityType, subject.entityId).map { view(it) }

    /** One request; `403` unless the caller is the requester, an assignee of it, a delegate of an assignee, or may read every request. */
    public fun get(
        id: UUID,
        mayReadAll: Boolean,
    ): ApprovalRequestView {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        val request = store.findRequest(id) ?: if (mayReadAll) notFound() else forbidden()
        if (!mayReadAll && !isParticipant(request, caller.id)) forbidden()
        return view(request)
    }

    /** A page of requests. Without [mayReadAll] only the caller's own requests are listed. */
    public fun list(
        filter: RequestFilter,
        mayReadAll: Boolean,
        limit: Int,
        after: RequestPosition?,
    ): RequestList {
        val page = store.list(visible(filter, mayReadAll), limit, after)
        return RequestList(page.items.map { view(it) }, page.hasMore)
    }

    /** How many requests match (same visibility as [list]). */
    public fun count(
        filter: RequestFilter,
        mayReadAll: Boolean,
    ): Int = store.count(visible(filter, mayReadAll))

    private fun visible(
        filter: RequestFilter,
        mayReadAll: Boolean,
    ): RequestFilter = if (mayReadAll) filter else filter.copy(requestedBy = (TenantContext.currentCaller ?: unauthenticated()).id)

    /** "My approvals": the requests that wait for the calling person, directly or as a delegate. */
    public fun inbox(): List<InboxItem> {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        return store.inbox(caller.id, today()).map { e ->
            val r = e.request
            InboxItem(
                r.id,
                r.flow,
                ApprovalSubject(r.subjectModule, r.subjectEntityType, r.subjectEntityId, r.title, r.link),
                r.requestedBy,
                e.step.index,
                e.step.name,
                e.step.dueAt,
                e.onBehalfOf,
                r.createdAt,
            )
        }
    }

    // ----- delegation

    /**
     * Makes a delegation from [delegator] to [delegateId] (PRD L1). The caller must be the delegator, or may manage others'
     * ([mayManageOthers], PRD L3). Begins its own unit of work.
     */
    public fun delegate(
        delegator: UUID,
        delegateId: UUID,
        from: LocalDate,
        to: LocalDate,
        flowNames: List<String>?,
        mayManageOthers: Boolean,
    ): ApprovalDelegation {
        checkMayActFor(delegator, mayManageOthers)
        val problems = Violations()
        if (to.isBefore(from) || to.isAfter(from.plusDays(MAX_DELEGATION_DAYS))) problems.invalid("to")
        if (!flowNames.isNullOrEmpty() && flowNames.any { flows.find(it) == null }) problems.invalid("flows")
        problems.throwIfAny()
        if (delegateId == delegator || directory.contacts(listOf(delegateId)).isEmpty()) {
            refuse(ApprovalErrors.INVALID_DELEGATION, STATUS_UNPROCESSABLE)
        }
        val joined = flowNames?.takeIf { it.isNotEmpty() }?.distinct()?.joinToString(",")
        val entity = ApprovalDelegation(ids.next(), delegator, delegateId, from, to, joined, clock.instant())
        return commitMapped {
            unit.runSerializable { outbox ->
                store.add(entity)
                audit?.recordChange(
                    outbox,
                    MODULE,
                    DELEGATION_ENTITY,
                    AuditKind.CREATE,
                    entity.id.toString(),
                    AuditChanges.between(null, node(entity), emptyList()),
                )
                entity
            }
        }
    }

    /** Removes a delegation; the caller must be its delegator or may manage others' ([mayManageOthers]). */
    public fun removeDelegation(
        id: UUID,
        mayManageOthers: Boolean,
    ) {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        commitMapped {
            unit.runSerializable { outbox ->
                val entity = store.findDelegation(id) ?: notFound()
                if (entity.delegatorId != caller.id && !mayManageOthers) notFound()
                store.remove(entity)
                audit?.recordChange(
                    outbox,
                    MODULE,
                    DELEGATION_ENTITY,
                    AuditKind.DELETE,
                    entity.id.toString(),
                    AuditChanges.between(node(entity), null, emptyList()),
                )
            }
        }
    }

    /**
     * The delegations of [delegator] (everyone's when null) that have not ended. Another person's, or everyone's, only for a
     * caller who [mayManageOthers].
     */
    public fun delegations(
        delegator: UUID?,
        mayManageOthers: Boolean,
    ): List<ApprovalDelegation> {
        if (delegator == null) {
            if (!mayManageOthers) forbidden()
        } else {
            checkMayActFor(delegator, mayManageOthers)
        }
        return store.delegations(delegator, today())
    }

    private fun checkMayActFor(
        person: UUID,
        mayManageOthers: Boolean,
    ) {
        val caller = TenantContext.currentCaller ?: unauthenticated()
        if (person != caller.id && !mayManageOthers) forbidden()
    }

    /** The registered flows, for the read-only page. */
    public val registeredFlows: Collection<ApprovalFlow> get() = flows.all

    // ----- reminders and escalation (the job)

    /**
     * Sends the reminders and adds the fallbacks that are due now (PRD W2 to W5). Each step is handled in a unit of work of
     * its own, so one failure does not hold back the others, and a second run finds nothing left to do: the e-mails are
     * keyed by request, step and number, and the escalation is marked on the step. Returns how many steps changed.
     */
    public fun runDue(): Int {
        val now = clock.instant()
        var handled = 0
        for (due in store.dueSteps(now, options.maxStepsPerRun)) {
            val changed =
                runCatching { unit.runSerializable { outbox -> handleDue(outbox, due.requestId, due.index, now) } }
                    .getOrElse { failure ->
                        if (failure !is Exception) throw failure
                        // A conflict means another instance of the job got there first. Any other failure is this step's
                        // alone (its unit of work was rolled back): the others are still handled and it is tried again.
                        if (failure !is ConcurrencyConflictException) {
                            LOG.log(System.Logger.Level.WARNING, "Approvals job: step ${due.index} of ${due.requestId} failed", failure)
                        }
                        false
                    }
            if (changed) handled++
        }
        return handled
    }

    private fun handleDue(
        outbox: Outbox,
        requestId: UUID,
        index: Int,
        now: Instant,
    ): Boolean {
        val request = store.findRequest(requestId)
        val step = store.steps(requestId).firstOrNull { it.index == index }
        if (request == null || step == null || request.state != RequestStates.PENDING || request.currentStep != index) return false
        val snapshot = FlowRegistry.read(request.flowSnapshot).steps[index]
        val assignments = store.assignments(request.id).filter { it.stepIndex == index }
        val reminded = remindIfDue(request, step, snapshot, assignments, now)
        val escalated = escalateIfDue(outbox, request, step, snapshot, assignments, now)
        if (!reminded && !escalated) return false
        store.save(step)
        request.updatedAt = now
        request.version = newVersion()
        store.save(request)
        return true
    }

    private fun remindIfDue(
        request: ApprovalRequest,
        step: ApprovalStep,
        snapshot: StepSnapshot,
        assignments: List<ApprovalAssignment>,
        now: Instant,
    ): Boolean {
        val reminderAt = step.nextReminderAt
        if (reminderAt == null || reminderAt > now || step.remindersSent >= options.maxRemindersPerStep) return false
        val waiting = assignments.filter { !it.approved }.map { it.principalId }
        step.remindersSent++
        notifier.send(MailKind.REMINDER, request, step.name, step.index, step.remindersSent, waiting, null, step.dueAt)
        val every = snapshot.remindEverySeconds
        step.nextReminderAt =
            if (every != null && step.remindersSent < options.maxRemindersPerStep) now.plus(Duration.ofSeconds(every)) else null
        return true
    }

    private fun escalateIfDue(
        outbox: Outbox,
        request: ApprovalRequest,
        step: ApprovalStep,
        snapshot: StepSnapshot,
        assignments: List<ApprovalAssignment>,
        now: Instant,
    ): Boolean {
        val due = step.dueAt
        if (step.escalatedAt != null || !snapshot.hasEscalation || due == null || due > now) return false
        val fallback = resolver.resolve(snapshot.escalationRoles, snapshot.escalationNamedUserSettings)
        val existing = assignments.map { it.principalId }.toSet()
        val added = fallback.filter { it !in existing }
        added.forEach { store.add(ApprovalAssignment(ids.next(), request.id, step.index, it, AssigneeSources.FALLBACK)) }
        step.escalatedAt = now
        audit?.recordAction(outbox, MODULE, REQUEST_ENTITY, request.id.toString(), "escalate")
        outbox.publish(
            ApprovalEvents.STEP_ESCALATED,
            StepEscalatedData(
                request.id,
                request.flow,
                request.flowVersion,
                eventSubject(request),
                request.requestedBy,
                step.name,
                due,
                added.size,
            ),
            request.id.toString(),
        )
        notifier.send(MailKind.ESCALATED, request, step.name, step.index, 0, added, null, due)
        return true
    }

    // ----- helpers

    private fun requester(): Pair<UUID, UUID?> {
        val caller: Caller = TenantContext.currentCaller ?: unauthenticated()
        return when {
            caller.kind == PrincipalKind.USER -> caller.id to null
            caller.kind == PrincipalKind.AGENT && caller.onBehalfOf != null -> caller.onBehalfOf!! to caller.id
            else -> forbidden()
        }
    }

    private fun validate(request: SubmitApproval) {
        val problems = Violations()
        val subject = request.subject
        if (subject.module.isBadText(MAX_SUBJECT_PART)) problems.invalid("subject/module")
        if (subject.entityType.isBadText(MAX_SUBJECT_PART)) problems.invalid("subject/entityType")
        if (subject.entityId.isBadText(MAX_ENTITY_ID)) problems.invalid("subject/entityId")
        if (subject.title.isBadText(MAX_TITLE)) problems.invalid("subject/title")
        if (subject.link != null && subject.link!!.length > MAX_LINK) problems.invalid("subject/link")
        if (request.idempotencyKey != null && request.idempotencyKey!!.length > MAX_KEY) problems.invalid("idempotencyKey")
        val data = request.data
        if (data != null &&
            (!data.isObject || data.toString().toByteArray(Charsets.UTF_8).size > options.maxDataBytes)
        ) {
            problems.invalid("data")
        }
        problems.throwIfAny()
    }

    private fun checkDecision(
        outcome: String,
        comment: String?,
    ) {
        val problems = Violations()
        if (outcome != Outcomes.APPROVE && outcome != Outcomes.REJECT) problems.invalid("outcome")
        if (comment != null && comment.length > MAX_COMMENT) problems.tooLong("comment")
        if (outcome == Outcomes.REJECT && comment == null) problems.required("comment")
        problems.throwIfAny()
    }

    // Makes step [index] current: resolves its approvers now (PRD S4), sets the deadline and the first reminder. The
    // assignments are returned for the caller to add, so every change is made before a record is handed to the store.
    private fun activate(
        request: ApprovalRequest,
        steps: List<ApprovalStep>,
        snapshot: FlowSnapshot,
        index: Int,
        now: Instant,
    ): List<ApprovalAssignment> {
        val definition = snapshot.steps[index]
        val step = steps[index]
        val approvers = resolver.resolve(definition.roles, definition.namedUserSettings)
        if (approvers.isEmpty()) refuse(ApprovalErrors.NO_APPROVER, STATUS_UNPROCESSABLE, mapOf("step" to step.name))
        val zone = Deadlines.zone(settings.string(ApprovalsSettings.TIME_ZONE, SettingContext(TenantContext.requireTenantId())))
        step.state = StepStates.CURRENT
        step.startedAt = now
        step.escalates = definition.hasEscalation
        step.dueAt = Deadlines.dueAt(now, definition.deadlineWorkingDays, definition.calendar, zone, workingDays)
        val before = definition.remindBeforeSeconds
        val due = step.dueAt
        step.nextReminderAt = if (due != null && before != null) due.minus(Duration.ofSeconds(before)) else null
        request.currentStep = index
        return approvers.map { ApprovalAssignment(ids.next(), request.id, index, it, AssigneeSources.APPROVER) }
    }

    private fun finish(
        request: ApprovalRequest,
        steps: List<ApprovalStep>,
        state: String,
        now: Instant,
    ) {
        request.state = state
        request.decidedAt = now
        request.updatedAt = now
        request.currentStep = null
        request.pendingMarker = ApprovalRequest.finalMarker(request.id)
        for (step in steps.filter { it.state == StepStates.CURRENT || it.state == StepStates.WAITING }) {
            step.state = StepStates.CANCELLED
            step.nextReminderAt = null
        }
    }

    private fun saveEnded(
        request: ApprovalRequest,
        steps: List<ApprovalStep>,
    ) {
        steps.forEach { store.save(it) }
        request.version = newVersion()
        store.save(request)
    }

    private fun persist(
        request: ApprovalRequest,
        steps: List<ApprovalStep>,
        assignments: List<ApprovalAssignment>,
    ) {
        store.add(request)
        steps.forEach { store.add(it) }
        assignments.forEach { store.add(it) }
    }

    private fun publishSubmitted(
        outbox: Outbox,
        request: ApprovalRequest,
        current: ApprovalStep?,
        assigneeCount: Int,
    ) {
        outbox.publish(
            ApprovalEvents.REQUEST_SUBMITTED,
            RequestSubmittedData(
                request.id,
                request.flow,
                request.flowVersion,
                eventSubject(request),
                request.requestedBy,
                current?.name,
                current?.index,
                assigneeCount,
            ),
            request.id.toString(),
        )
    }

    private fun eventSubject(r: ApprovalRequest) =
        ApprovalEventSubject(r.subjectModule, r.subjectEntityType, r.subjectEntityId, r.title, r.link)

    private fun today(): LocalDate {
        val zone = Deadlines.zone(settings.string(ApprovalsSettings.TIME_ZONE, SettingContext(TenantContext.requireTenantId())))
        return LocalDate.now(clock.withZone(zone))
    }

    private fun delegatorsOf(
        person: UUID,
        flow: String,
        today: LocalDate,
    ): Set<UUID> =
        store
            .activeDelegationsTo(person, today)
            .filter { it.covers(today, flow) }
            .map { it.delegatorId }
            .toSet()

    private fun selfApprovalAllowed(flow: String): Boolean {
        val list = settings.string(ApprovalsSettings.ALLOW_SELF_APPROVAL, SettingContext(TenantContext.requireTenantId()))
        return list
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .contains(flow)
    }

    private fun isParticipant(
        request: ApprovalRequest,
        person: UUID,
    ): Boolean {
        if (request.requestedBy == person) return true
        val assignments = store.assignments(request.id)
        if (assignments.any { it.principalId == person }) return true
        val delegators = delegatorsOf(person, request.flow, today())
        return assignments.any { it.principalId in delegators }
    }

    // A lost race on a request is the 409 of PRD X2.
    private fun <T> commitMapped(work: () -> T): T =
        try {
            work()
        } catch (_: ConcurrencyConflictException) {
            refuse(ApprovalErrors.STEP_CHANGED, STATUS_CONFLICT)
        }

    private fun node(d: ApprovalDelegation) =
        JsonNodeFactory.instance.objectNode().also {
            it.put("delegatorId", d.delegatorId.toString())
            it.put("delegateId", d.delegateId.toString())
            it.put("fromDate", d.fromDate.toString())
            it.put("toDate", d.toDate.toString())
            it.put("flows", d.flows)
        }

    private fun view(request: ApprovalRequest): ApprovalRequestView {
        val steps = store.steps(request.id)
        val assignments = store.assignments(request.id)
        val decisions = store.decisions(request.id)
        val rules = FlowRegistry.read(request.flowSnapshot).steps
        return ApprovalRequestView(
            request.id,
            request.flow,
            request.flowVersion,
            ApprovalSubject(request.subjectModule, request.subjectEntityType, request.subjectEntityId, request.title, request.link),
            ApprovalState.entries.firstOrNull { it.wireName == request.state } ?: ApprovalState.PENDING,
            request.requestedBy,
            request.currentStep,
            request.createdAt,
            request.decidedAt,
            steps.sortedBy { it.index }.map { s ->
                ApprovalStepView(
                    s.index,
                    s.name,
                    rules[s.index].rule,
                    s.state,
                    s.dueAt,
                    assignments.filter { it.stepIndex == s.index }.map { it.principalId }.sortedBy { it.toString() },
                )
            },
            decisions.sortedWith(compareBy({ it.decidedAt }, { it.id.toString() })).map {
                ApprovalDecisionView(it.id, it.stepIndex, it.decidedBy, it.onBehalfOf, it.outcome, it.comment, it.decidedAt)
            },
            request.version,
        )
    }

    private companion object {
        val LOG: System.Logger = System.getLogger(ApprovalService::class.java.name)
        const val REQUEST_ENTITY = "ApprovalRequest"
        const val DELEGATION_ENTITY = "ApprovalDelegation"
        const val STATUS_CONFLICT = 409
        const val STATUS_UNPROCESSABLE = 422
        const val RACE_ATTEMPTS = 2
        const val MAX_COMMENT = 2000
        const val MAX_REASON = 100
        const val MAX_SUBJECT_PART = 100
        const val MAX_ENTITY_ID = 128
        const val MAX_TITLE = 200
        const val MAX_LINK = 500
        const val MAX_KEY = 255
        const val MAX_DELEGATION_DAYS = 366L
    }
}
