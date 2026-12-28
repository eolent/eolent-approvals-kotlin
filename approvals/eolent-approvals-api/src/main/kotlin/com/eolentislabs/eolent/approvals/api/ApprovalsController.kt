package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.ApprovalErrors
import com.eolentislabs.eolent.approvals.application.ApprovalService
import com.eolentislabs.eolent.approvals.application.RequestFilter
import com.eolentislabs.eolent.approvals.contracts.ApprovalState
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.DeniedAttempt
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import com.eolentislabs.eolent.web.security.SecurityAudit
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

internal const val READ_ALL = "Approvals.Requests.Read"
internal const val MANAGE_DELEGATIONS = "Approvals.Delegations.Manage"

/** The operations of the manifest (`approvals*`): requests, decisions, "My approvals", delegations and the flows. */
@RestController
@Suppress("TooManyFunctions") // One function per operation of the manifest.
public class ApprovalsController(
    private val approvals: ApprovalService,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
    private val audit: ObjectProvider<SecurityAudit>,
) {
    // What the caller holds is read from the access check, never from the request (PRD L3, R-permissions).
    private fun holds(permission: String): Boolean {
        val caller = TenantContext.currentCaller ?: throw PlatformException(PlatformErrors.UNAUTHENTICATED)
        return access.holds(caller, TenantContext.currentTenantId, PermissionName(permission))
    }

    @GetMapping("/api/v1/approvals/requests")
    @EolentOperation("approvalsRequestsList", authenticated = true)
    @EolentList(
        filters =
            [
                ListFilter("state"),
                ListFilter("flow"),
                ListFilter("subject.module"),
                ListFilter("subject.entityType"),
                ListFilter("subject.entityId"),
            ],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
        searchable = false,
    )
    public fun list(request: ListRequest): ListPage<RequestResponse> {
        requireNewestFirst(request)
        val state = request.single("state")
        if (state != null && ApprovalState.entries.none { it.wireName == state }) throw invalidParameter("filter[state]")
        val filter =
            RequestFilter(
                state = state,
                flow = request.single("flow"),
                subjectModule = request.single("subject.module"),
                subjectEntityType = request.single("subject.entityType"),
                subjectEntityId = request.single("subject.entityId"),
            )
        val readAll = holds(READ_ALL)
        val total = if (request.includeTotal) approvals.count(filter, readAll).toLong() else null
        val page = approvals.list(filter, readAll, request.limit, position(request))
        return cursors.page(page.items.map(::show), request, page.hasMore, { listOf(it.createdAt.toString(), it.id.toString()) }, total)
    }

    @PostMapping("/api/v1/approvals/requests")
    @EolentOperation("approvalsRequestsSubmit", idempotent = true)
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    @ResponseStatus(HttpStatus.CREATED)
    public fun submit(
        @RequestBody body: SubmitBody,
    ): RequestResponse = show(approvals.submitAndCommit(body.toRequest()))

    @GetMapping("/api/v1/approvals/requests/{requestId}")
    @EolentOperation("approvalsRequestsGet", authenticated = true)
    public fun get(
        @PathVariable requestId: String,
    ): RequestResponse = show(approvals.get(id(requestId), holds(READ_ALL)))

    @PostMapping("/api/v1/approvals/requests/{requestId}/actions/decide")
    @EolentOperation("approvalsRequestsDecide", authenticated = true, idempotent = true)
    @ApiResponse(
        responseCode = "200",
        content = [Content(mediaType = "application/json", schema = Schema(implementation = RequestResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun decide(
        @PathVariable requestId: String,
        @RequestBody body: DecideBody,
        http: HttpServletRequest,
    ): RequestResponse =
        try {
            show(approvals.decide(id(requestId), body.toRequest()))
        } catch (refused: ModuleException) {
            // A refused decision of an agent is a denied entry of the audit log (PRD D6, A1).
            if (refused.type.code.value == ApprovalErrors.AGENTS_CANNOT_DECIDE) recordDenied(http)
            throw refused
        }

    @PostMapping("/api/v1/approvals/requests/{requestId}/actions/withdraw")
    @EolentOperation("approvalsRequestsWithdraw", authenticated = true, idempotent = true)
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun withdraw(
        @PathVariable requestId: String,
    ) {
        approvals.withdrawAndCommit(id(requestId))
    }

    @GetMapping("/api/v1/approvals/inbox")
    @EolentOperation("approvalsInboxList", authenticated = true)
    public fun inbox(): ItemList<InboxResponse> = ItemList(approvals.inbox().map(::show))

    @GetMapping("/api/v1/approvals/delegations")
    @EolentOperation("approvalsDelegationsList", authenticated = true)
    public fun delegations(): ItemList<DelegationResponse> {
        val caller = TenantContext.currentCaller ?: throw PlatformException(PlatformErrors.UNAUTHENTICATED)
        val manage = holds(MANAGE_DELEGATIONS)
        // A manager sees everyone's; anyone else sees their own.
        return ItemList(approvals.delegations(if (manage) null else caller.id, manage).map(::show))
    }

    @PostMapping("/api/v1/approvals/delegations")
    @EolentOperation("approvalsDelegationsCreate", authenticated = true, idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun createDelegation(
        @RequestBody body: CreateDelegationBody,
    ): DelegationResponse {
        body.check()
        val caller = TenantContext.currentCaller ?: throw PlatformException(PlatformErrors.UNAUTHENTICATED)
        val delegation =
            approvals.delegate(
                body.delegatorId ?: caller.id,
                body.delegateId!!,
                body.from!!,
                body.to!!,
                body.flows,
                holds(MANAGE_DELEGATIONS),
            )
        return show(delegation)
    }

    @DeleteMapping("/api/v1/approvals/delegations/{delegationId}")
    @EolentOperation("approvalsDelegationsDelete", authenticated = true)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun deleteDelegation(
        @PathVariable delegationId: String,
    ) {
        approvals.removeDelegation(id(delegationId), holds(MANAGE_DELEGATIONS))
    }

    @GetMapping("/api/v1/approvals/flows")
    @EolentOperation("approvalsFlowsList")
    public fun flows(): ItemList<FlowResponse> = ItemList(approvals.registeredFlows.sortedBy { it.name }.map(::show))

    private fun recordDenied(http: HttpServletRequest) {
        val caller = TenantContext.currentCaller ?: return
        audit.ifAvailable?.denied?.record(
            DeniedAttempt(caller, TenantContext.currentTenantId, "approvalsRequestsDecide", http.method, http.requestURI),
        )
    }
}
