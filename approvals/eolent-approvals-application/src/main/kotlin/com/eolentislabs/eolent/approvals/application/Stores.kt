package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.domain.ApprovalAssignment
import com.eolentislabs.eolent.approvals.domain.ApprovalDecision
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.approvals.domain.ApprovalStep
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Where the list of requests continues: the creation time and id of the last request of the previous page (newest first). */
public data class RequestPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** What a list of requests is narrowed to; null means any. */
public data class RequestFilter(
    val state: String? = null,
    val flow: String? = null,
    val subjectModule: String? = null,
    val subjectEntityType: String? = null,
    val subjectEntityId: String? = null,
    val requestedBy: UUID? = null,
)

/** A page of requests, newest first. */
public data class RequestPage(
    val items: List<ApprovalRequest>,
    val hasMore: Boolean,
)

/**
 * A request that waits for a person, with the step that waits. [onBehalfOf] is the assignee the person may decide for as a
 * delegate, or null when they are the assignee themselves.
 */
public data class InboxEntry(
    val request: ApprovalRequest,
    val step: ApprovalStep,
    val onBehalfOf: UUID?,
)

/**
 * Reads and writes the module's tables in the current tenant, joined to the transaction of the unit of work that runs the
 * use case. A loaded record is changed in place and written back with `save`; `save` of a request fails with
 * `ConcurrencyConflictException` when its stored version is no longer the one that was loaded, which is how two deciders
 * racing cannot both move a request (PRD X2).
 */
@Suppress("TooManyFunctions") // Every query the use cases need, as in the .NET store.
public interface ApprovalStore {
    public fun findRequest(id: UUID): ApprovalRequest?

    /** The pending request with this marker, or null. */
    public fun findPending(marker: String): ApprovalRequest?

    public fun add(request: ApprovalRequest)

    public fun add(step: ApprovalStep)

    public fun add(assignment: ApprovalAssignment)

    public fun add(decision: ApprovalDecision)

    public fun add(delegation: ApprovalDelegation)

    public fun save(request: ApprovalRequest)

    public fun save(step: ApprovalStep)

    public fun save(assignment: ApprovalAssignment)

    public fun remove(delegation: ApprovalDelegation)

    /** The steps of the request in order, including those added in this unit of work. */
    public fun steps(requestId: UUID): List<ApprovalStep>

    /** The assignments of the request, including those added in this unit of work. */
    public fun assignments(requestId: UUID): List<ApprovalAssignment>

    /** The decisions of the request in the order they were made. */
    public fun decisions(requestId: UUID): List<ApprovalDecision>

    /** The requests of a subject, newest first. */
    public fun findBySubject(
        module: String,
        entityType: String,
        entityId: String,
    ): List<ApprovalRequest>

    /** A page of requests, newest first. */
    public fun list(
        filter: RequestFilter,
        limit: Int,
        after: RequestPosition?,
    ): RequestPage

    /** How many requests match. */
    public fun count(filter: RequestFilter): Int

    /**
     * The requests whose current step waits for [principal] (an assignee who has not decided) or for a delegator whose
     * delegation covers [today] and the flow: one entry per request, the person's own assignment first, oldest request first.
     */
    public fun inbox(
        principal: UUID,
        today: LocalDate,
    ): List<InboxEntry>

    /** The delegations to [delegateId] that cover [today]. */
    public fun activeDelegationsTo(
        delegateId: UUID,
        today: LocalDate,
    ): List<ApprovalDelegation>

    /** The delegations a person made, or all of them when [delegator] is null; delegations that ended before [since] are left out. */
    public fun delegations(
        delegator: UUID?,
        since: LocalDate,
    ): List<ApprovalDelegation>

    public fun findDelegation(id: UUID): ApprovalDelegation?

    /**
     * The current steps whose reminder is due at [now] (`nextReminderAt`), or whose deadline has passed and that have a
     * fallback not yet added (`escalates` and no `escalatedAt`), earliest deadline first, steps with no deadline last (then
     * by id), at most [max]. A step with neither must not be returned: it would take a slot of [max] on every run for nothing.
     */
    public fun dueSteps(
        now: Instant,
        max: Int,
    ): List<ApprovalStep>
}
