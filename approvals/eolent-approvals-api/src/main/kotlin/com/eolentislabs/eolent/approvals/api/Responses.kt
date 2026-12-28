package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.InboxItem
import com.eolentislabs.eolent.approvals.contracts.ApprovalDecisionView
import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalRequestView
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepView
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A list that is one page: the items of a short, bounded list. */
public data class ItemList<T>(
    val items: List<T>,
)

/** The record an approval is for. */
public data class SubjectResponse(
    val module: String,
    val entityType: String,
    val entityId: String,
    val title: String,
    val link: String? = null,
)

public data class StepResponse(
    val index: Int,
    val name: String,
    val rule: String,
    val state: String,
    val dueAt: Instant?,
    val assignees: List<UUID>,
)

public data class DecisionResponse(
    val id: UUID,
    val step: Int,
    val decidedBy: UUID,
    val onBehalfOf: UUID?,
    val outcome: String,
    val comment: String?,
    val decidedAt: Instant,
)

/** An approval request with its steps and decisions. */
public data class RequestResponse(
    val id: UUID,
    val flow: String,
    val flowVersion: Int,
    val subject: SubjectResponse,
    val state: RequestState,
    val requestedBy: UUID,
    val currentStep: Int?,
    val createdAt: Instant,
    val decidedAt: Instant?,
    val steps: List<StepResponse>,
    val decisions: List<DecisionResponse>,
    val version: String,
)

public data class InboxResponse(
    val requestId: UUID,
    val flow: String,
    val subject: SubjectResponse,
    val requestedBy: UUID,
    val stepIndex: Int,
    val stepName: String,
    val dueAt: Instant?,
    val onBehalfOf: UUID?,
    val createdAt: Instant,
)

public data class DelegationResponse(
    val id: UUID,
    val delegatorId: UUID,
    val delegateId: UUID,
    val from: LocalDate,
    val to: LocalDate,
    val flows: List<String>?,
    val createdAt: Instant,
)

public data class FlowStepResponse(
    val name: String,
    val rule: String,
    val roles: List<String>,
    val namedUserSettings: List<String>,
    val deadlineWorkingDays: Int?,
    val calendar: String,
    val hasSkipCondition: Boolean,
    val hasEscalation: Boolean,
)

public data class FlowResponse(
    val name: String,
    val version: Int,
    val steps: List<FlowStepResponse>,
)

private fun subject(s: ApprovalSubject) = SubjectResponse(s.module, s.entityType, s.entityId, s.title, s.link)

private fun step(s: ApprovalStepView) = StepResponse(s.index, s.name, s.rule, s.state, s.dueAt, s.assignees)

private fun decision(d: ApprovalDecisionView) = DecisionResponse(d.id, d.step, d.decidedBy, d.onBehalfOf, d.outcome, d.comment, d.decidedAt)

/** The states of a request, as the wire names them. */
public enum class RequestState {
    @JsonProperty("pending")
    PENDING,

    @JsonProperty("approved")
    APPROVED,

    @JsonProperty("rejected")
    REJECTED,

    @JsonProperty("withdrawn")
    WITHDRAWN,

    @JsonProperty("cancelled")
    CANCELLED,
}

internal fun show(r: ApprovalRequestView) =
    RequestResponse(
        r.id,
        r.flow,
        r.flowVersion,
        subject(r.subject),
        RequestState.valueOf(r.state.name),
        r.requestedBy,
        r.currentStep,
        r.createdAt,
        r.decidedAt,
        r.steps.map(::step),
        r.decisions.map(::decision),
        r.version,
    )

internal fun show(i: InboxItem) =
    InboxResponse(i.requestId, i.flow, subject(i.subject), i.requestedBy, i.stepIndex, i.stepName, i.dueAt, i.onBehalfOf, i.createdAt)

internal fun show(d: ApprovalDelegation) =
    DelegationResponse(d.id, d.delegatorId, d.delegateId, d.fromDate, d.toDate, d.flowNames().takeIf { it.isNotEmpty() }, d.createdAt)

internal fun show(f: ApprovalFlow) =
    FlowResponse(
        f.name,
        f.version,
        f.steps.map {
            FlowStepResponse(
                it.name,
                it.rule.wireName,
                it.approvers.roles,
                it.approvers.namedUserSettings,
                it.deadlineWorkingDays,
                it.calendar,
                it.skipWhen != null,
                it.escalation != null,
            )
        },
    )
