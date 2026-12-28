package com.eolentislabs.eolent.approvals.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DomainTest {
    private val request = UUID.randomUUID()

    private fun assignment(
        source: String,
        approved: Boolean,
    ) = ApprovalAssignment(UUID.randomUUID(), request, 0, UUID.randomUUID(), source).also { it.approved = approved }

    @Test
    @Trait("requirement", "D3")
    fun `under any the first approval settles the step`() {
        val assignments = listOf(assignment(AssigneeSources.APPROVER, true), assignment(AssigneeSources.APPROVER, false))
        assertTrue(StepRules.isApproved(StepRules.ANY, assignments))
        assertFalse(StepRules.isApproved(StepRules.ANY, assignments.map { assignment(AssigneeSources.APPROVER, false) }))
    }

    @Test
    @Trait("requirement", "D3")
    fun `under all every approver must approve`() {
        assertFalse(
            StepRules.isApproved(
                StepRules.ALL,
                listOf(assignment(AssigneeSources.APPROVER, true), assignment(AssigneeSources.APPROVER, false)),
            ),
        )
        assertTrue(
            StepRules.isApproved(
                StepRules.ALL,
                listOf(assignment(AssigneeSources.APPROVER, true), assignment(AssigneeSources.APPROVER, true)),
            ),
        )
    }

    @Test
    @Trait("requirement", "D3")
    fun `a step with nobody assigned is never approved`() {
        assertFalse(StepRules.isApproved(StepRules.ANY, emptyList()))
        assertFalse(StepRules.isApproved(StepRules.ALL, emptyList()))
    }

    @Test
    @Trait("requirement", "W3")
    fun `under all one approval of the fallback is enough, and the fallback never makes it harder`() {
        val original = assignment(AssigneeSources.APPROVER, false)
        val fallback = assignment(AssigneeSources.FALLBACK, false)
        assertFalse(StepRules.isApproved(StepRules.ALL, listOf(original, fallback)))
        fallback.approved = true
        assertTrue(StepRules.isApproved(StepRules.ALL, listOf(original, fallback)))
        fallback.approved = false
        original.approved = true
        assertTrue(StepRules.isApproved(StepRules.ALL, listOf(original, fallback)))
    }

    private fun delegation(
        from: String,
        to: String,
        flows: String?,
    ) = ApprovalDelegation(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        LocalDate.parse(from),
        LocalDate.parse(to),
        flows,
        Instant.EPOCH,
    )

    @Test
    @Trait("requirement", "L1")
    fun `a delegation covers its dates inclusively`() {
        val d = delegation("2026-12-14", "2026-12-18", null)
        assertFalse(d.covers(LocalDate.parse("2026-12-13"), "purchase-request"))
        assertTrue(d.covers(LocalDate.parse("2026-12-14"), "purchase-request"))
        assertTrue(d.covers(LocalDate.parse("2026-12-18"), "purchase-request"))
        assertFalse(d.covers(LocalDate.parse("2026-12-19"), "purchase-request"))
    }

    @Test
    @Trait("requirement", "L1")
    fun `a delegation for named flows covers only those`() {
        val d = delegation("2026-12-14", "2026-12-18", "leave-request, purchase-request")
        val day = LocalDate.parse("2026-12-15")
        assertTrue(d.covers(day, "purchase-request"))
        assertTrue(d.covers(day, "leave-request"))
        assertFalse(d.covers(day, "contract"))
    }

    @Test
    @Trait("requirement", "D7")
    fun `a final request is final and only a pending one is not`() {
        assertFalse(RequestStates.isFinal(RequestStates.PENDING))
        listOf(RequestStates.APPROVED, RequestStates.REJECTED, RequestStates.WITHDRAWN, RequestStates.CANCELLED)
            .forEach { assertTrue(RequestStates.isFinal(it)) }
    }

    @Test
    @Trait("requirement", "S2")
    fun `a final request has a marker of its own so it never blocks a new one`() {
        val a = ApprovalRequest.finalMarker(UUID.randomUUID())
        val b = ApprovalRequest.finalMarker(UUID.randomUUID())
        assertTrue(a != b)
        assertEquals(
            "purchase-request|purchasing|PurchaseRequest|42",
            ApprovalRequest.markerFor("purchase-request", "purchasing", "PurchaseRequest", "42"),
        )
    }
}
