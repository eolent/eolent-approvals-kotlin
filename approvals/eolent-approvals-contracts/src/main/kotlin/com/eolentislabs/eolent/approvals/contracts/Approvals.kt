package com.eolentislabs.eolent.approvals.contracts

import com.eolentislabs.eolent.kernel.outbox.Outbox
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The record being approved: where it lives and how a person recognises it. The module never reads the record itself
 * (hub ADR 0009).
 *
 * [title] is shown in the inbox and in e-mails: no more than a person needs. [link] is a path or URL of the record in the
 * application, or null.
 */
public data class ApprovalSubject(
    val module: String,
    val entityType: String,
    val entityId: String,
    val title: String,
    val link: String? = null,
)

/** How the approvers of a step decide. */
public enum class ApproverRule(
    public val wireName: String,
) {
    /** The first decision of one approver settles the step. */
    ANY("any"),

    /** Every approver must approve; one rejection rejects. */
    ALL("all"),
}

/**
 * Who the approvers of a step (or its escalation fallback) are: everyone who holds a role in the tenant and the named
 * users that a tenant setting lists. [roles] are role names of the identity module; [namedUserSettings] are names of
 * `string` settings of scope `tenant`, each holding comma-separated principal ids, declared in the manifest of the module
 * that declares the flow.
 */
public data class StepApprovers(
    val roles: List<String> = emptyList(),
    val namedUserSettings: List<String> = emptyList(),
) {
    /** These approvers and the users that these settings list too. */
    public fun andNamedUsers(vararg settingNames: String): StepApprovers = copy(namedUserSettings = namedUserSettings + settingNames)

    /** These approvers and the holders of these roles too. */
    public fun andRoles(vararg roleNames: String): StepApprovers = copy(roles = roles + roleNames)

    public companion object {
        /** The holders of these roles. */
        public fun ofRoles(vararg roleNames: String): StepApprovers = StepApprovers(roles = roleNames.toList())

        /** The users that these settings list. */
        public fun ofNamedUsers(vararg settingNames: String): StepApprovers = StepApprovers(namedUserSettings = settingNames.toList())
    }
}

/**
 * One decision point of a flow.
 *
 * - [name]: unique in the flow; it is shown to people.
 * - [skipWhen]: evaluated once, when the request is submitted, on the request's `data`: true skips the step. Null never skips.
 * - [deadlineWorkingDays]: the deadline is this many working days after the day the step starts, in the tenant's time zone.
 * - [calendar]: a calendar of the hub's `spec/jobs.md` section 6: `workingDays`, `workingDays:CZ` or `workingDays:US`.
 * - [remindBefore]: the first reminder is this long before the deadline; needs a deadline.
 * - [remindEvery]: further reminders follow at this interval (at most ten per step); null for just the first.
 * - [escalation]: added as approvers once when the deadline has passed and the step is still open; needs a deadline.
 */
@Suppress("LongParameterList") // The table of PRD F1: one parameter per property of a step.
public data class ApprovalStepDefinition(
    val name: String,
    val approvers: StepApprovers,
    val rule: ApproverRule = ApproverRule.ANY,
    val skipWhen: ((JsonNode) -> Boolean)? = null,
    val deadlineWorkingDays: Int? = null,
    val calendar: String = "workingDays",
    val remindBefore: Duration? = null,
    val remindEvery: Duration? = null,
    val escalation: StepApprovers? = null,
)

/**
 * A named, versioned list of steps, declared in code and registered as a bean. [name] is lower-case and hyphenated,
 * `<module>-<flow>` style (`purchase-request`). Raise [version] (1 or more) when the steps change: running requests finish
 * on the version they started with. [steps] are one to ten.
 */
public data class ApprovalFlow(
    val name: String,
    val version: Int,
    val steps: List<ApprovalStepDefinition>,
)

/** Where a request is. */
public enum class ApprovalState(
    public val wireName: String,
) {
    /** Waiting for a decision. */
    PENDING("pending"),

    /** Approved: the last step was approved, or every step was skipped. */
    APPROVED("approved"),

    /** Rejected at a step. */
    REJECTED("rejected"),

    /** The requester took it back. */
    WITHDRAWN("withdrawn"),

    /** The owning module ended it (for example, the record was deleted). */
    CANCELLED("cancelled"),
}

/**
 * What the owning module asks for: the [flow] (the name of a registered flow), the [subject], a small JSON object [data]
 * for skip conditions (at most 16 KiB; not a copy of the record) or null, and an [idempotencyKey]: a repeat with the key
 * of the pending request returns that request instead of `409 Approvals.Requests.AlreadyPending`.
 */
public data class SubmitApproval(
    val flow: String,
    val subject: ApprovalSubject,
    val data: JsonNode? = null,
    val idempotencyKey: String? = null,
)

/** One step of a request: its [rule] is `any` or `all`, its [state] one of the step states, [assignees] who may decide it now. */
public data class ApprovalStepView(
    val index: Int,
    val name: String,
    val rule: String,
    val state: String,
    val dueAt: Instant?,
    val assignees: List<UUID>,
)

/** One person's decision on one step. */
public data class ApprovalDecisionView(
    val id: UUID,
    val step: Int,
    val decidedBy: UUID,
    val onBehalfOf: UUID?,
    val outcome: String,
    val comment: String?,
    val decidedAt: Instant,
)

/** A request with its steps and decisions. */
public data class ApprovalRequestView(
    val id: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalSubject,
    val state: ApprovalState,
    val requestedBy: UUID,
    val currentStep: Int?,
    val createdAt: Instant,
    val decidedAt: Instant?,
    val steps: List<ApprovalStepView>,
    val decisions: List<ApprovalDecisionView>,
    val version: String,
)

/** Finds a record's requests without the title and link. */
public data class ApprovalSubjectKey(
    val module: String,
    val entityType: String,
    val entityId: String,
)

/**
 * What other modules use of the Approvals module (hub ADR 0009). The writing methods run in the caller's unit of work:
 * the changes, the audit entries, the events and the e-mails are committed (or rolled back) with it, so pass the
 * [Outbox] of that unit of work. Safe to repeat: withdrawing a request that is already withdrawn, and cancelling a subject with
 * no pending request, change nothing; withdrawing any other final request is `409 Approvals.Requests.NotPending`.
 */
public interface Approvals {
    /**
     * Starts a request for the subject. The requester is the calling person (for an agent, the user it acts for).
     *
     * @throws com.eolentislabs.eolent.kernel.errors.ModuleException `409 Approvals.Requests.AlreadyPending` when the
     * subject has a pending request of the flow, `422 Approvals.Requests.NoApprover` when a step has nobody to decide.
     */
    public fun submit(
        outbox: Outbox,
        request: SubmitApproval,
    ): ApprovalRequestView

    /** The requester withdraws a pending request. `403` for anyone else. */
    public fun withdraw(
        outbox: Outbox,
        requestId: UUID,
    )

    /**
     * The owning module ends every pending request of the subject, with its own [reasonCode] (lower-case letters, digits
     * and hyphens). Returns how many it ended.
     */
    public fun cancel(
        outbox: Outbox,
        subject: ApprovalSubjectKey,
        reasonCode: String,
    ): Int

    /** The requests of the subject, newest first. */
    public fun forSubject(subject: ApprovalSubjectKey): List<ApprovalRequestView>
}

/** What a [DecisionPolicy] is asked before a decision is recorded. */
public data class DecisionContext(
    val request: ApprovalRequestView,
    val step: Int,
    val decidedBy: UUID,
    val onBehalfOf: UUID?,
    val outcome: String,
    val comment: String?,
)

/** An optional check inside the decide transaction (the extension point of `approvals-compliance`). None is registered by default. */
public fun interface DecisionPolicy {
    /**
     * Null to allow the decision, or an error code (`Module.Area.Name`) that refuses it. The status is `422` for now: the PRD
     * says `403`, which the kernel does not allow a module code (see AGENTS.md).
     */
    public fun check(context: DecisionContext): String?
}

/**
 * The names of the events of the module (PRD section 7). Their data carries ids, titles and comments, never an e-mail address
 * or the request's `data`.
 */
public object ApprovalEvents {
    public const val REQUEST_SUBMITTED: String = "approvals.request.submitted"
    public const val STEP_DECIDED: String = "approvals.step.decided"
    public const val STEP_ESCALATED: String = "approvals.step.escalated"
    public const val REQUEST_APPROVED: String = "approvals.request.approved"
    public const val REQUEST_REJECTED: String = "approvals.request.rejected"
    public const val REQUEST_WITHDRAWN: String = "approvals.request.withdrawn"
    public const val REQUEST_CANCELLED: String = "approvals.request.cancelled"
}

/** The part of the data of every event of the module that identifies the record. */
public data class ApprovalEventSubject(
    val module: String,
    val entityType: String,
    val entityId: String,
    val title: String,
    val link: String?,
)

/** The data of `approvals.request.submitted`. */
public data class RequestSubmittedData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val currentStep: String?,
    val currentStepIndex: Int?,
    val assigneeCount: Int,
)

/** The data of `approvals.step.decided`. */
public data class StepDecidedData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val step: String,
    val decisionId: UUID,
    val decidedBy: UUID,
    val onBehalfOf: UUID?,
    val outcome: String,
    val comment: String?,
)

/** The data of `approvals.step.escalated`. */
public data class StepEscalatedData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val step: String,
    val dueAt: Instant,
    val addedCount: Int,
)

/** The data of `approvals.request.approved`. */
public data class RequestApprovedData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val decidedAt: Instant,
)

/** The data of `approvals.request.rejected`. */
public data class RequestRejectedData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val decidedAt: Instant,
    val step: String,
    val decidedBy: UUID,
    val comment: String?,
)

/** The data of `approvals.request.withdrawn`. */
public data class RequestWithdrawnData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val withdrawnBy: UUID,
)

/** The data of `approvals.request.cancelled`. */
public data class RequestCancelledData(
    val requestId: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: ApprovalEventSubject,
    val requestedBy: UUID,
    val reasonCode: String,
)
