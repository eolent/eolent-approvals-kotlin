package com.eolentislabs.eolent.approvals.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The state names stored in the tables (also what the API shows). */
public object RequestStates {
    public const val PENDING: String = "pending"
    public const val APPROVED: String = "approved"
    public const val REJECTED: String = "rejected"
    public const val WITHDRAWN: String = "withdrawn"
    public const val CANCELLED: String = "cancelled"

    /** Whether [state] is final: a final request never changes (PRD D7). */
    public fun isFinal(state: String): Boolean = state != PENDING
}

/** The state names of a step. */
public object StepStates {
    public const val WAITING: String = "waiting"
    public const val CURRENT: String = "current"
    public const val APPROVED: String = "approved"
    public const val REJECTED: String = "rejected"
    public const val SKIPPED: String = "skipped"

    /** The request ended before the step was decided. */
    public const val CANCELLED: String = "cancelled"
}

/** Where an assignee comes from. */
public object AssigneeSources {
    /** The step's own approvers. */
    public const val APPROVER: String = "approver"

    /** Added by escalation. */
    public const val FALLBACK: String = "fallback"
}

/** The outcomes of a decision. */
public object Outcomes {
    public const val APPROVE: String = "approve"
    public const val REJECT: String = "reject"
}

/** One run of a flow for one subject. It keeps a snapshot of the steps it runs on (PRD F3). */
public class ApprovalRequest(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var flow: String = ""
    public var flowVersion: Int = 0

    /** The steps the request runs on, as JSON (names, rules, deadlines, reminders, escalation approvers). No code, no data. */
    public var flowSnapshot: String = "{}"
    public var subjectModule: String = ""
    public var subjectEntityType: String = ""
    public var subjectEntityId: String = ""

    /** What the approvers see. */
    public var title: String = ""

    /** A path or URL of the record, or null. */
    public var link: String? = null

    /** The small JSON object of the submit (skip conditions); never shown by the API or put into an event. */
    public var dataJson: String? = null

    /** The person who asked (for an agent, the user it acts for). */
    public var requestedBy: UUID = UUID(0, 0)

    /** The agent that submitted it, or null. */
    public var submittedByAgent: UUID? = null

    /** The key of the submit, so a repeat of it is the same request. */
    public var idempotencyKey: String? = null
    public var state: String = RequestStates.PENDING

    /** Index of the current step, or null when the request is final. */
    public var currentStep: Int? = null

    /**
     * What makes "one pending request per subject and flow" a unique index: the subject and flow while pending,
     * `final:<id>` afterwards (which is unique by itself), so a final request never blocks a new one and no filtered
     * index (which databases spell differently) is needed.
     */
    public var pendingMarker: String = ""
    public var cancelReason: String? = null

    /** When it became final, or null. */
    public var decidedAt: Instant? = null

    /** The concurrency token and the version the API shows. */
    public var version: String = ""

    /** The version this record had when the store read it (or wrote it): `save` fails when the stored one is another. */
    public var loadedVersion: String = ""
    public var updatedAt: Instant = createdAt

    public companion object {
        /** The value of [pendingMarker] of a pending request. */
        public fun markerFor(
            flow: String,
            module: String,
            entityType: String,
            entityId: String,
        ): String = listOf(flow, module, entityType, entityId).joinToString("|")

        /** The value of [pendingMarker] of a final request. */
        public fun finalMarker(id: UUID): String = "final:" + id.toString().replace("-", "")
    }
}

/** One step of a request, as it ran. */
public class ApprovalStep(
    public val id: UUID,
    public val requestId: UUID,
    public val index: Int,
    public val name: String,
) {
    public var state: String = StepStates.WAITING

    /** The deadline, or null. */
    public var dueAt: Instant? = null

    /** When the step became current. */
    public var startedAt: Instant? = null

    /** When the next reminder is due, or null when none is. */
    public var nextReminderAt: Instant? = null
    public var remindersSent: Int = 0

    /** When the fallback was added, or null. */
    public var escalatedAt: Instant? = null

    /** Whether the flow gives this step a fallback, so the job looks at it once its deadline has passed. */
    public var escalates: Boolean = false
}

/** A person who may decide a step, resolved when the step became current (PRD S4). */
public class ApprovalAssignment(
    public val id: UUID,
    public val requestId: UUID,
    public val stepIndex: Int,
    public val principalId: UUID,
    public val source: String = AssigneeSources.APPROVER,
) {
    /** True once this person (or their delegate) approved. */
    public var approved: Boolean = false
}

/** One decision. Never changed or deleted (PRD D7). */
public class ApprovalDecision(
    public val id: UUID,
    public val requestId: UUID,
    public val stepIndex: Int,
    public val decidedBy: UUID,
    public val onBehalfOf: UUID?,
    public val outcome: String,
    public val comment: String?,
    public val decidedAt: Instant,
)

/** A person's authorisation of another to decide for them for a date range (PRD L1). */
public class ApprovalDelegation(
    public val id: UUID,
    public val delegatorId: UUID,
    public val delegateId: UUID,
    public val fromDate: LocalDate,
    public val toDate: LocalDate,
    public val flows: String?,
    public val createdAt: Instant,
) {
    /** Whether it applies on [day] to [flow]. */
    public fun covers(
        day: LocalDate,
        flow: String,
    ): Boolean = !day.isBefore(fromDate) && !day.isAfter(toDate) && (flows == null || flowNames().contains(flow))

    /** The flows it is limited to (empty: every flow). */
    public fun flowNames(): List<String> =
        flows
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}

/** The rules of one step that need no database (PRD D3 and W3). */
public object StepRules {
    public const val ANY: String = "any"
    public const val ALL: String = "all"

    /**
     * Whether the step is approved. Under `any` the first approval settles it. Under `all` every original assignee must
     * have approved, or one approval of the escalation fallback is enough: escalation can unblock a step and never makes
     * it harder to complete (PRD W3).
     */
    public fun isApproved(
        rule: String,
        assignments: Collection<ApprovalAssignment>,
    ): Boolean {
        if (assignments.isEmpty()) return false
        if (rule == ANY) return assignments.any { it.approved }
        return assignments.any { it.source == AssigneeSources.FALLBACK && it.approved } ||
            assignments.filter { it.source == AssigneeSources.APPROVER }.all { it.approved }
    }
}
