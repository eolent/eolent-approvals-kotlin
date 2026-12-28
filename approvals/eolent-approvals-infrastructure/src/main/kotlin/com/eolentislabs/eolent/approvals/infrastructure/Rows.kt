package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.data.TenantScopedEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// The rows of the module's tables. Tenant-scoped (Hibernate adds the tenant to every statement) and open, like every member
// of an entity, so that Hibernate can make lazy proxies. No associations: a row names another by its id and the stores load
// what a use case needs, so no statement is a surprise.

@Entity
@Table(name = "approvals_requests")
internal open class RequestRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var flow: String = "",
    @field:Column(name = "flow_version", nullable = false) open var flowVersion: Int = 0,
    @field:Column(name = "flow_snapshot", nullable = false) open var flowSnapshot: String = "{}",
    @field:Column(name = "subject_module", nullable = false, length = 100) open var subjectModule: String = "",
    @field:Column(name = "subject_entity_type", nullable = false, length = 100) open var subjectEntityType: String = "",
    @field:Column(name = "subject_entity_id", nullable = false, length = 128) open var subjectEntityId: String = "",
    @field:Column(nullable = false, length = 255) open var title: String = "",
    @field:Column(length = 500) open var link: String? = null,
    @field:Column open var data: String? = null,
    @field:Column(name = "requested_by", nullable = false) open var requestedBy: UUID = UUID(0, 0),
    @field:Column(name = "submitted_by_agent") open var submittedByAgent: UUID? = null,
    @field:Column(name = "idempotency_key", length = 255) open var idempotencyKey: String? = null,
    @field:Column(nullable = false, length = 20) open var state: String = "",
    @field:Column(name = "current_step") open var currentStep: Int? = null,
    @field:Column(name = "pending_marker", nullable = false, length = 600) open var pendingMarker: String = "",
    @field:Column(name = "cancel_reason", length = 100) open var cancelReason: String? = null,
    @field:Column(name = "decided_at") open var decidedAt: Instant? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "approvals_steps")
internal open class StepRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "request_id", nullable = false) open var requestId: UUID = UUID(0, 0),
    @field:Column(name = "step_index", nullable = false) open var stepIndex: Int = 0,
    @field:Column(nullable = false, length = 100) open var name: String = "",
    @field:Column(nullable = false, length = 20) open var state: String = "",
    @field:Column(name = "due_at") open var dueAt: Instant? = null,
    @field:Column(name = "started_at") open var startedAt: Instant? = null,
    @field:Column(name = "next_reminder_at") open var nextReminderAt: Instant? = null,
    @field:Column(name = "reminders_sent", nullable = false) open var remindersSent: Int = 0,
    @field:Column(name = "escalated_at") open var escalatedAt: Instant? = null,
    @field:Column(nullable = false) open var escalates: Boolean = false,
) : TenantScopedEntity()

@Entity
@Table(name = "approvals_assignments")
internal open class AssignmentRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "request_id", nullable = false) open var requestId: UUID = UUID(0, 0),
    @field:Column(name = "step_index", nullable = false) open var stepIndex: Int = 0,
    @field:Column(name = "principal_id", nullable = false) open var principalId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 20) open var source: String = "",
    @field:Column(nullable = false) open var approved: Boolean = false,
) : TenantScopedEntity()

@Entity
@Table(name = "approvals_decisions")
internal open class DecisionRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "request_id", nullable = false) open var requestId: UUID = UUID(0, 0),
    @field:Column(name = "step_index", nullable = false) open var stepIndex: Int = 0,
    @field:Column(name = "decided_by", nullable = false) open var decidedBy: UUID = UUID(0, 0),
    @field:Column(name = "on_behalf_of") open var onBehalfOf: UUID? = null,
    @field:Column(nullable = false, length = 10) open var outcome: String = "",
    @field:Column(length = 2000) open var comment: String? = null,
    @field:Column(name = "decided_at", nullable = false) open var decidedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

@Entity
@Table(name = "approvals_delegations")
internal open class DelegationRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "delegator_id", nullable = false) open var delegatorId: UUID = UUID(0, 0),
    @field:Column(name = "delegate_id", nullable = false) open var delegateId: UUID = UUID(0, 0),
    @field:Column(name = "from_date", nullable = false) open var fromDate: LocalDate = LocalDate.EPOCH,
    @field:Column(name = "to_date", nullable = false) open var toDate: LocalDate = LocalDate.EPOCH,
    @field:Column(length = 1000) open var flows: String? = null,
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()
