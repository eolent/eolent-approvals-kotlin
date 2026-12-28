package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.DecideRequest
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.contracts.SubmitApproval
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.web.openapi.ApiRequired
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

/** The record an approval is for. */
public data class SubjectBody(
    @ApiRequired val module: String?,
    @ApiRequired val entityType: String?,
    @ApiRequired val entityId: String?,
    @ApiRequired val title: String?,
    val link: String? = null,
)

/** The body of `approvalsRequestsSubmit`. */
public data class SubmitBody(
    @ApiRequired val flow: String?,
    val subject: SubjectBody,
    /** What the flow's skip conditions read: a JSON object, small. Null is the same as `{}`. */
    val data: JsonNode?,
    /** Another way to make a submit safe to repeat (the owning module's own key); the header does it for a client. */
    val idempotencyKey: String?,
) {
    internal fun toRequest(): SubmitApproval {
        val missing = Missing()
        missing.check("flow", flow)
        missing.check("subject/module", subject.module)
        missing.check("subject/entityType", subject.entityType)
        missing.check("subject/entityId", subject.entityId)
        missing.check("subject/title", subject.title)
        missing.throwIfAny()
        val s = subject
        return SubmitApproval(flow!!, ApprovalSubject(s.module!!, s.entityType!!, s.entityId!!, s.title!!, s.link), data, idempotencyKey)
    }
}

/** The body of `approvalsRequestsDecide`. */
public data class DecideBody(
    @ApiRequired val step: Int?,
    @ApiRequired val outcome: String?,
    val comment: String?,
) {
    internal fun toRequest(): DecideRequest {
        val missing = Missing()
        missing.check("step", step)
        missing.check("outcome", outcome)
        missing.throwIfAny()
        return DecideRequest(step!!, outcome!!, comment)
    }
}

/** The body of `approvalsDelegationsCreate`; [delegatorId] is the calling person unless another is named (and the caller may manage). */
public data class CreateDelegationBody(
    @ApiRequired val delegateId: UUID?,
    @ApiRequired val from: LocalDate?,
    @ApiRequired val to: LocalDate?,
    val flows: List<String>?,
    val delegatorId: UUID?,
) {
    internal fun check() {
        val missing = Missing()
        missing.check("delegateId", delegateId)
        missing.check("from", from)
        missing.check("to", to)
        missing.throwIfAny()
    }
}

// The `required` items of a body that left out what the operation cannot do without.
private class Missing {
    private val items = mutableListOf<ValidationItem>()

    fun check(
        field: String,
        value: Any?,
    ) {
        if (value == null || (value is String && value.isBlank())) {
            items += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/$field"))
        }
    }

    fun throwIfAny() {
        if (items.isNotEmpty()) throw ValidationException(items.toList())
    }
}
