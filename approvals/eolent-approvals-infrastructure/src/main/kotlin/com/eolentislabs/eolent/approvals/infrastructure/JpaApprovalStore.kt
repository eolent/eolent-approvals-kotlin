package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.approvals.application.ApprovalStore
import com.eolentislabs.eolent.approvals.application.InboxEntry
import com.eolentislabs.eolent.approvals.application.RequestFilter
import com.eolentislabs.eolent.approvals.application.RequestPage
import com.eolentislabs.eolent.approvals.application.RequestPosition
import com.eolentislabs.eolent.approvals.domain.ApprovalAssignment
import com.eolentislabs.eolent.approvals.domain.ApprovalDecision
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.approvals.domain.ApprovalStep
import com.eolentislabs.eolent.approvals.domain.RequestStates
import com.eolentislabs.eolent.approvals.domain.StepStates
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import jakarta.persistence.EntityManager
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private fun <T> EntityManager.query(
    jpql: String,
    type: Class<T>,
    vararg parameters: Pair<String, Any?>,
    limit: Int? = null,
): List<T> {
    val query = createQuery(jpql, type)
    parameters.forEach { (name, value) -> query.setParameter(name, value) }
    limit?.let { query.setMaxResults(it) }
    return query.resultList
}

/** The request store of the module on JPA: a loaded record is changed in place and written back by `save`. */
@Suppress("TooManyFunctions") // Every query the use cases need, as the port says.
internal class JpaApprovalStore(
    private val em: EntityManager,
) : ApprovalStore {
    // ----- requests

    override fun findRequest(id: UUID): ApprovalRequest? = em.find(RequestRow::class.java, id)?.let(::toDomain)

    override fun findPending(marker: String): ApprovalRequest? =
        em
            .query("select r from RequestRow r where r.pendingMarker = :m", RequestRow::class.java, "m" to marker, limit = 1)
            .firstOrNull()
            ?.let(::toDomain)

    override fun add(request: ApprovalRequest) {
        val row = RequestRow(request.id, createdAt = request.createdAt)
        copy(request, row)
        em.persist(row)
        request.loadedVersion = request.version
    }

    // A request that changed since it was loaded fails here when the stored version is another one, or at the flush, where the
    // row's version column is checked for a change made after this unit read it (PRD X2).
    override fun save(request: ApprovalRequest) {
        val row = em.find(RequestRow::class.java, request.id) ?: throw ConcurrencyConflictException()
        if (row.etag != request.loadedVersion) throw ConcurrencyConflictException()
        copy(request, row)
        request.loadedVersion = request.version
    }

    override fun findBySubject(
        module: String,
        entityType: String,
        entityId: String,
    ): List<ApprovalRequest> =
        em
            .query(
                "select r from RequestRow r where r.subjectModule = :m and r.subjectEntityType = :t and r.subjectEntityId = :i " +
                    "order by r.createdAt desc, r.id desc",
                RequestRow::class.java,
                "m" to module,
                "t" to entityType,
                "i" to entityId,
            ).map(::toDomain)

    private fun where(filter: RequestFilter): Pair<String, List<Pair<String, Any?>>> {
        val clauses = mutableListOf<String>()
        val parameters = mutableListOf<Pair<String, Any?>>()

        fun add(
            name: String,
            column: String,
            value: Any?,
        ) {
            if (value != null) {
                clauses += "r.$column = :$name"
                parameters += name to value
            }
        }
        add("state", "state", filter.state)
        add("flow", "flow", filter.flow)
        add("module", "subjectModule", filter.subjectModule)
        add("type", "subjectEntityType", filter.subjectEntityType)
        add("entity", "subjectEntityId", filter.subjectEntityId)
        add("by", "requestedBy", filter.requestedBy)
        return clauses.joinToString(" and ") to parameters
    }

    override fun list(
        filter: RequestFilter,
        limit: Int,
        after: RequestPosition?,
    ): RequestPage {
        val (clause, parameters) = where(filter)
        val conditions = mutableListOf<String>()
        if (clause.isNotEmpty()) conditions += clause
        val all = parameters.toMutableList()
        if (after != null) {
            conditions += "(r.createdAt < :afterAt or (r.createdAt = :afterAt and r.id < :afterId))"
            all += "afterAt" to after.createdAt
            all += "afterId" to after.id
        }
        val rows =
            em.query(
                "select r from RequestRow r" + (if (conditions.isEmpty()) "" else " where " + conditions.joinToString(" and ")) +
                    " order by r.createdAt desc, r.id desc",
                RequestRow::class.java,
                *all.toTypedArray(),
                limit = limit + 1,
            )
        return RequestPage(rows.take(limit).map(::toDomain), rows.size > limit)
    }

    override fun count(filter: RequestFilter): Int {
        val (clause, parameters) = where(filter)
        val query =
            em.createQuery(
                "select count(r) from RequestRow r" + (if (clause.isEmpty()) "" else " where $clause"),
                Long::class.javaObjectType,
            )
        parameters.forEach { (name, value) -> query.setParameter(name, value) }
        return query.singleResult.toInt()
    }

    // ----- steps, assignments, decisions

    override fun add(step: ApprovalStep) {
        val row = StepRow(step.id, step.requestId, step.index, step.name)
        copy(step, row)
        em.persist(row)
    }

    override fun save(step: ApprovalStep) {
        copy(step, em.find(StepRow::class.java, step.id) ?: throw ConcurrencyConflictException())
    }

    override fun steps(requestId: UUID): List<ApprovalStep> =
        em
            .query(
                "select s from StepRow s where s.requestId = :r order by s.stepIndex",
                StepRow::class.java,
                "r" to requestId,
            ).map(::toDomain)

    override fun add(assignment: ApprovalAssignment) {
        em.persist(
            AssignmentRow(
                assignment.id,
                assignment.requestId,
                assignment.stepIndex,
                assignment.principalId,
                assignment.source,
                assignment.approved,
            ),
        )
    }

    override fun save(assignment: ApprovalAssignment) {
        val row = em.find(AssignmentRow::class.java, assignment.id) ?: throw ConcurrencyConflictException()
        row.approved = assignment.approved
    }

    override fun assignments(requestId: UUID): List<ApprovalAssignment> =
        em
            .query(
                "select a from AssignmentRow a where a.requestId = :r order by a.stepIndex, a.id",
                AssignmentRow::class.java,
                "r" to requestId,
            ).map(::toDomain)

    override fun add(decision: ApprovalDecision) {
        em.persist(
            DecisionRow(
                decision.id,
                decision.requestId,
                decision.stepIndex,
                decision.decidedBy,
                decision.onBehalfOf,
                decision.outcome,
                decision.comment,
                decision.decidedAt,
            ),
        )
    }

    override fun decisions(requestId: UUID): List<ApprovalDecision> =
        em
            .query(
                "select d from DecisionRow d where d.requestId = :r order by d.decidedAt, d.id",
                DecisionRow::class.java,
                "r" to requestId,
            ).map {
                ApprovalDecision(it.id, it.requestId, it.stepIndex, it.decidedBy, it.onBehalfOf, it.outcome, it.comment, it.decidedAt)
            }

    // ----- the inbox and the delegations

    override fun inbox(
        principal: UUID,
        today: LocalDate,
    ): List<InboxEntry> {
        val delegations = activeDelegationsTo(principal, today)
        val people = (delegations.map { it.delegatorId } + principal).distinct()
        val rows =
            em.query(
                "select r from RequestRow r where r.state = :pending and exists (" +
                    "select a.id from AssignmentRow a where a.requestId = r.id and a.stepIndex = r.currentStep " +
                    "and a.approved = false and a.principalId in :people) order by r.createdAt, r.id",
                RequestRow::class.java,
                "pending" to RequestStates.PENDING,
                "people" to people,
            )
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        // Only the current step of each request, and the assignments that still wait on it.
        val steps =
            em.query(
                "select s from StepRow s, RequestRow r where r.id in :ids and s.requestId = r.id and s.stepIndex = r.currentStep",
                StepRow::class.java,
                "ids" to ids,
            )
        val waiting =
            em
                .query(
                    "select a from AssignmentRow a, RequestRow r where r.id in :ids and a.requestId = r.id " +
                        "and a.stepIndex = r.currentStep and a.approved = false",
                    AssignmentRow::class.java,
                    "ids" to ids,
                ).groupBy { it.requestId }
        return rows.mapNotNull { row ->
            val current = row.currentStep ?: return@mapNotNull null
            val step = steps.firstOrNull { it.requestId == row.id && it.stepIndex == current } ?: return@mapNotNull null
            val mine = waiting[row.id].orEmpty().filter { it.stepIndex == current }
            val via =
                if (mine.any { it.principalId == principal }) {
                    null
                } else {
                    mine
                        .firstOrNull { a -> delegations.any { it.delegatorId == a.principalId && it.covers(today, row.flow) } }
                        ?.principalId ?: return@mapNotNull null
                }
            InboxEntry(toDomain(row), toDomain(step), via)
        }
    }

    override fun add(delegation: ApprovalDelegation) {
        em.persist(
            DelegationRow(
                delegation.id,
                delegation.delegatorId,
                delegation.delegateId,
                delegation.fromDate,
                delegation.toDate,
                delegation.flows,
                delegation.createdAt,
            ),
        )
    }

    override fun remove(delegation: ApprovalDelegation) {
        em.find(DelegationRow::class.java, delegation.id)?.let(em::remove)
    }

    override fun findDelegation(id: UUID): ApprovalDelegation? = em.find(DelegationRow::class.java, id)?.let(::toDomain)

    override fun activeDelegationsTo(
        delegateId: UUID,
        today: LocalDate,
    ): List<ApprovalDelegation> =
        em
            .query(
                "select d from DelegationRow d where d.delegateId = :p and d.fromDate <= :today and d.toDate >= :today " +
                    "order by d.fromDate, d.id",
                DelegationRow::class.java,
                "p" to delegateId,
                "today" to today,
            ).map(::toDomain)

    override fun delegations(
        delegator: UUID?,
        since: LocalDate,
    ): List<ApprovalDelegation> =
        em
            .query(
                "select d from DelegationRow d where d.toDate >= :since" + (if (delegator == null) "" else " and d.delegatorId = :p") +
                    " order by d.fromDate, d.id",
                DelegationRow::class.java,
                "since" to since,
                *(if (delegator == null) emptyArray() else arrayOf("p" to delegator)),
            ).map(::toDomain)

    // ----- the job

    override fun dueSteps(
        now: Instant,
        max: Int,
    ): List<ApprovalStep> =
        em
            .query(
                "select s from StepRow s where s.state = :current and ((s.nextReminderAt is not null and s.nextReminderAt <= :now) " +
                    "or (s.escalates = true and s.escalatedAt is null and s.dueAt is not null and s.dueAt <= :now)) " +
                    "order by case when s.dueAt is null then 1 else 0 end, s.dueAt, s.id",
                StepRow::class.java,
                "current" to StepStates.CURRENT,
                "now" to now,
                limit = max,
            ).map(::toDomain)

    // ----- mapping

    private fun copy(
        r: ApprovalRequest,
        row: RequestRow,
    ) {
        row.flow = r.flow
        row.flowVersion = r.flowVersion
        row.flowSnapshot = r.flowSnapshot
        row.subjectModule = r.subjectModule
        row.subjectEntityType = r.subjectEntityType
        row.subjectEntityId = r.subjectEntityId
        row.title = r.title
        row.link = r.link
        row.data = r.dataJson
        row.requestedBy = r.requestedBy
        row.submittedByAgent = r.submittedByAgent
        row.idempotencyKey = r.idempotencyKey
        row.state = r.state
        row.currentStep = r.currentStep
        row.pendingMarker = r.pendingMarker
        row.cancelReason = r.cancelReason
        row.decidedAt = r.decidedAt
        row.etag = r.version
        row.updatedAt = r.updatedAt
    }

    private fun toDomain(row: RequestRow): ApprovalRequest {
        val r = ApprovalRequest(row.id, row.createdAt)
        r.flow = row.flow
        r.flowVersion = row.flowVersion
        r.flowSnapshot = row.flowSnapshot
        r.subjectModule = row.subjectModule
        r.subjectEntityType = row.subjectEntityType
        r.subjectEntityId = row.subjectEntityId
        r.title = row.title
        r.link = row.link
        r.dataJson = row.data
        r.requestedBy = row.requestedBy
        r.submittedByAgent = row.submittedByAgent
        r.idempotencyKey = row.idempotencyKey
        r.state = row.state
        r.currentStep = row.currentStep
        r.pendingMarker = row.pendingMarker
        r.cancelReason = row.cancelReason
        r.decidedAt = row.decidedAt
        r.version = row.etag
        r.loadedVersion = row.etag
        r.updatedAt = row.updatedAt
        return r
    }

    private fun copy(
        s: ApprovalStep,
        row: StepRow,
    ) {
        row.state = s.state
        row.dueAt = s.dueAt
        row.startedAt = s.startedAt
        row.nextReminderAt = s.nextReminderAt
        row.remindersSent = s.remindersSent
        row.escalatedAt = s.escalatedAt
        row.escalates = s.escalates
    }

    private fun toDomain(row: StepRow): ApprovalStep {
        val s = ApprovalStep(row.id, row.requestId, row.stepIndex, row.name)
        s.state = row.state
        s.dueAt = row.dueAt
        s.startedAt = row.startedAt
        s.nextReminderAt = row.nextReminderAt
        s.remindersSent = row.remindersSent
        s.escalatedAt = row.escalatedAt
        s.escalates = row.escalates
        return s
    }

    private fun toDomain(row: AssignmentRow): ApprovalAssignment =
        ApprovalAssignment(row.id, row.requestId, row.stepIndex, row.principalId, row.source).also { it.approved = row.approved }

    private fun toDomain(row: DelegationRow): ApprovalDelegation =
        ApprovalDelegation(row.id, row.delegatorId, row.delegateId, row.fromDate, row.toDate, row.flows, row.createdAt)
}
