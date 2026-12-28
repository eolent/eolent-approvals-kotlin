package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalState
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubject
import com.eolentislabs.eolent.approvals.contracts.ApprovalSubjectKey
import com.eolentislabs.eolent.approvals.contracts.ApproverRule
import com.eolentislabs.eolent.approvals.contracts.DecisionPolicy
import com.eolentislabs.eolent.approvals.contracts.SubmitApproval
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ApprovalServiceTest {
    private val h = Harness()
    private val ann = h.person()
    private val manager = h.person("Manager")
    private val otherManager = h.person("Manager")

    private fun code(failure: ModuleException) = failure.type.code.value

    private fun forbidden(block: () -> Unit) = assertEquals(403, assertFailsWith<PlatformException> { block() }.type.status)

    private fun finance(vararg people: UUID) = h.set("Tester.Finance", people.joinToString(","))

    // ----- submitting

    @Test
    @Trait("requirement", "S1")
    fun `the owning module submits a subject and gets the request with its steps`() {
        finance(h.person())
        val view = h.submit(ann, data = h.json("""{"amount": 1200}"""))
        assertEquals(ApprovalState.PENDING, view.state)
        assertEquals(ann, view.requestedBy)
        assertEquals("purchase-request", view.flow)
        assertEquals(ApprovalSubject("purchasing", "PurchaseRequest", "42", "Laptop for Ann", "/purchase-requests/42"), view.subject)
        assertEquals(listOf("manager", "finance"), view.steps.map { it.name })
        assertEquals(listOf("current", "waiting"), view.steps.map { it.state })
        assertEquals(0, view.currentStep)
    }

    @Test
    @Trait("requirement", "S1")
    fun `a submit with a bad subject, a data array or too much data is refused`() {
        assertFailsWith<ValidationException> {
            h.`as`(ann) { h.service.submitAndCommit(SubmitApproval("purchase-request", ApprovalSubject("", "T", "1", "x"))) }
        }
        assertFailsWith<ValidationException> { h.submit(ann, data = h.tree("[]")) }
        val big = h.json("""{"blob": "${"x".repeat(17 * 1024)}"}""")
        assertFailsWith<ValidationException> { h.submit(ann, data = big) }
    }

    @Test
    @Trait("requirement", "S1")
    fun `an unknown flow is 422`() {
        val failure = assertFailsWith<ModuleException> { h.submit(ann, flow = "nope") }
        assertEquals("Approvals.Flows.Unknown", code(failure))
        assertEquals(422, failure.type.status)
    }

    @Test
    @Trait("requirement", "S2")
    fun `a second pending request for the same subject and flow is 409 naming the first`() {
        val first = h.submit(ann)
        val failure = assertFailsWith<ModuleException> { h.submit(ann) }
        assertEquals("Approvals.Requests.AlreadyPending", code(failure))
        assertEquals(409, failure.type.status)
        assertEquals(first.id, failure.arguments["requestId"])
        // Another flow or another record is fine.
        h.submit(ann, entityId = "43")
    }

    @Test
    @Trait("requirement", "S2")
    fun `a repeat with the key of the pending request returns it, and a final request never blocks a new one`() {
        val first = h.submit(ann, key = "k-1")
        assertEquals(first.id, h.submit(ann, key = "k-1").id)
        h.`as`(ann) { h.service.withdrawAndCommit(first.id) }
        val second = h.submit(ann)
        assertTrue(first.id != second.id)
        assertEquals(
            listOf(second.id, first.id),
            h
                .`as`(ann) {
                    h.service.forSubject(ApprovalSubjectKey("purchasing", "PurchaseRequest", "42"))
                }.map { it.id },
        )
    }

    @Test
    @Trait("requirement", "S3")
    fun `a step whose skip condition holds is skipped and the next one starts`() {
        val h2 =
            Harness(
                listOf(
                    com.eolentislabs.eolent.approvals.contracts.ApprovalFlow(
                        "two",
                        1,
                        listOf(
                            com.eolentislabs.eolent.approvals.contracts
                                .ApprovalStepDefinition(
                                    "small",
                                    com.eolentislabs.eolent.approvals.contracts.StepApprovers.ofRoles(
                                        "Manager",
                                    ),
                                    skipWhen = {
                                        it.get("amount").asInt() <
                                            500
                                    },
                                ),
                            com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition(
                                "big",
                                com.eolentislabs.eolent.approvals.contracts.StepApprovers
                                    .ofRoles("Director"),
                            ),
                        ),
                    ),
                ),
            )
        val requester = h2.person()
        h2.person("Director")
        val view = h2.submit(requester, "two", data = h2.json("""{"amount": 100}"""))
        assertEquals(listOf("skipped", "current"), view.steps.map { it.state })
        assertEquals(1, view.currentStep)
    }

    @Test
    @Trait("requirement", "S3")
    fun `when every step is skipped the request is approved at once with no decision`() {
        val h2 = Harness(listOf(Harness.single(skipWhen = { true })))
        val requester = h2.person()
        h2.person("Manager")
        val view = h2.submit(requester)
        assertEquals(ApprovalState.APPROVED, view.state)
        assertEquals(emptyList(), view.decisions)
        assertEquals(1, h2.eventsOf("approvals.request.approved").size)
        assertEquals(1, h2.eventsOf("approvals.request.submitted").size)
    }

    @Test
    @Trait("requirement", "S4")
    fun `the approvers are resolved and stored when the step becomes current`() {
        val view = h.submit(ann)
        assertEquals(listOf(manager, otherManager).sortedBy { it.toString() }, view.steps[0].assignees)
        // A third manager later does not change this step's approvers.
        h.person("Manager")
        assertEquals(
            2,
            h
                .`as`(ann) { h.service.get(view.id, mayReadAll = true) }
                .steps[0]
                .assignees.size,
        )
        assertEquals(
            2,
            h
                .eventsOf("approvals.request.submitted")
                .single()
                .data
                .get("assigneeCount")
                .asInt(),
        )
    }

    @Test
    @Trait("requirement", "S4")
    fun `a step with nobody to decide is 422 naming the step and nothing is stored`() {
        val empty = Harness(listOf(Harness.single()))
        val requester = empty.person()
        val failure = assertFailsWith<ModuleException> { empty.submit(requester) }
        assertEquals("Approvals.Requests.NoApprover", code(failure))
        assertEquals(422, failure.type.status)
        assertEquals("manager", failure.arguments["step"])
        assertEquals(0, empty.store.state.requests.size)
        assertEquals(0, empty.events.size)
        assertEquals(0, empty.mail.queued.size)
    }

    @Test
    @Trait("requirement", "S4")
    fun `a later step with nobody refuses the decide call and rolls it back, then the fix lets it go on`() {
        val view = h.submit(ann)
        val failure = assertFailsWith<ModuleException> { h.decide(manager, view.id, 0) }
        assertEquals("Approvals.Requests.NoApprover", code(failure))
        val after = h.`as`(manager) { h.service.get(view.id, true) }
        assertEquals(emptyList(), after.decisions)
        assertEquals(0, after.currentStep)
        assertEquals(0, h.eventsOf("approvals.step.decided").size)
        val mailBefore = h.mail.queued.size
        finance(h.person())
        assertEquals(1, h.decide(manager, view.id, 0).currentStep)
        assertTrue(h.mail.queued.size > mailBefore)
    }

    @Test
    @Trait("requirement", "S4")
    fun `a disabled user is never an approver`() {
        val disabled = h.person("Manager")
        h.directory.disable(disabled)
        val ids = h.submit(ann).steps[0].assignees
        assertFalse(disabled in ids)
        val named = h.person()
        val gone = h.person()
        h.directory.disable(gone)
        finance(named, gone)
        h.decide(manager, h.submit(ann, entityId = "7").id, 0)
        val finance =
            h.store.state.assignments
                .filter { it.stepIndex == 1 }
        assertEquals(listOf(named), finance.map { it.principalId })
    }

    @Test
    @Trait("requirement", "S6")
    fun `an agent may submit and the request records the user it acts for and the agent`() {
        val agent = UUID.randomUUID()
        val view =
            h.asCaller(h.agent(agent, ann)) {
                h.service.submitAndCommit(
                    SubmitApproval("purchase-request", ApprovalSubject("purchasing", "PurchaseRequest", "9", "Laptop")),
                )
            }
        assertEquals(ann, view.requestedBy)
        assertEquals(
            agent,
            h.store.state.requests[view.id]!!
                .submittedByAgent,
        )
    }

    // ----- deciding

    @Test
    @Trait("requirement", "D1")
    fun `an assignee approves with a comment and the request moves to the next step`() {
        val reviewer = h.person()
        finance(reviewer)
        val view = h.submit(ann)
        val moved = h.decide(manager, view.id, 0, comment = "  fine  ")
        assertEquals(1, moved.currentStep)
        assertEquals("fine", moved.decisions.single().comment)
        assertEquals(listOf("approved", "current"), moved.steps.map { it.state })
        val decided = h.eventsOf("approvals.step.decided").single()
        assertEquals("manager", decided.data.get("step").asString())
        assertEquals("approve", decided.data.get("outcome").asString())
    }

    @Test
    @Trait("requirement", "D1")
    fun `somebody who took no part in the request gets 403, and a rejection needs a comment`() {
        val view = h.submit(ann)
        forbidden { h.decide(h.person(), view.id, 0) }
        forbidden { h.decide(manager, UUID.randomUUID(), 0) }
        assertFailsWith<ValidationException> { h.decide(manager, view.id, 0, "reject", null) }
        assertFailsWith<ValidationException> { h.decide(manager, view.id, 0, "reject", "   ") }
        assertFailsWith<ValidationException> { h.decide(manager, view.id, 0, "maybe") }
        assertFailsWith<ValidationException> { h.decide(manager, view.id, 0, "approve", "x".repeat(2001)) }
    }

    @Test
    @Trait("requirement", "D1")
    fun `only the requester, an assignee, a decider or a delegate may read a request`() {
        val view = h.submit(ann)
        assertNotNull(h.`as`(ann) { h.service.get(view.id, false) })
        assertNotNull(h.`as`(manager) { h.service.get(view.id, false) })
        forbidden { h.`as`(h.person()) { h.service.get(view.id, false) } }
        forbidden { h.`as`(h.person()) { h.service.get(UUID.randomUUID(), false) } }
        assertNotNull(h.`as`(h.person()) { h.service.get(view.id, true) })
    }

    @Test
    @Trait("requirement", "D2")
    fun `a decision about a step that is no longer the current one is 409 and records nothing`() {
        finance(h.person())
        val view = h.submit(ann)
        h.decide(manager, view.id, 0)
        val failure = assertFailsWith<ModuleException> { h.decide(otherManager, view.id, 0) }
        assertEquals("Approvals.Requests.StepChanged", code(failure))
        assertEquals(409, failure.type.status)
        assertEquals(1, h.store.state.decisions.size)
    }

    @Test
    @Trait("requirement", "D3")
    fun `under any the first decision settles the step`() {
        val h2 = Harness(listOf(Harness.single()))
        val requester = h2.person()
        val m1 = h2.person("Manager")
        h2.person("Manager")
        val view = h2.submit(requester)
        assertEquals(ApprovalState.APPROVED, h2.decide(m1, view.id, 0).state)
    }

    @Test
    @Trait("requirement", "D3")
    @Trait("requirement", "X2")
    fun `under all every approver must approve and a person decides a step once`() {
        val h2 = Harness(listOf(Harness.single(rule = ApproverRule.ALL)))
        val requester = h2.person()
        val m1 = h2.person("Manager")
        val m2 = h2.person("Manager")
        val view = h2.submit(requester)
        assertEquals(ApprovalState.PENDING, h2.decide(m1, view.id, 0).state)
        val again = assertFailsWith<ModuleException> { h2.decide(m1, view.id, 0) }
        assertEquals("Approvals.Requests.AlreadyDecided", again.type.code.value)
        assertEquals(409, again.type.status)
        assertEquals(ApprovalState.APPROVED, h2.decide(m2, view.id, 0).state)
        assertEquals(2, h2.store.state.decisions.size)
    }

    @Test
    @Trait("requirement", "D4")
    fun `a rejection ends the request at once and later steps are not started`() {
        finance(h.person())
        val view = h.submit(ann)
        val rejected = h.decide(manager, view.id, 0, "reject", "too expensive")
        assertEquals(ApprovalState.REJECTED, rejected.state)
        assertEquals(null, rejected.currentStep)
        assertEquals(listOf("rejected", "cancelled"), rejected.steps.map { it.state })
        assertEquals(
            0,
            h.store.state.assignments
                .count { it.stepIndex == 1 },
        )
        val event = h.eventsOf("approvals.request.rejected").single()
        assertEquals("too expensive", event.data.get("comment").asString())
        assertEquals("manager", event.data.get("step").asString())
        // The requester is told, with the comment.
        assertTrue(h.mail.queued.any { it.subject.startsWith("Rejected") && "too expensive" in it.text })
    }

    @Test
    @Trait("requirement", "D5")
    fun `the requester cannot decide their own request unless the tenant allows it for the flow`() {
        val boss = h.person("Manager")
        val view = h.submit(boss)
        val failure = assertFailsWith<ModuleException> { h.decide(boss, view.id, 0) }
        assertEquals("Approvals.Requests.OwnRequest", code(failure))
        assertEquals(422, failure.type.status)
        assertEquals(0, h.store.state.decisions.size)
        h.set("Approvals.AllowSelfApproval", "leave-request, purchase-request")
        finance(h.person())
        assertEquals(1, h.decide(boss, view.id, 0).currentStep)
    }

    @Test
    @Trait("requirement", "D6")
    fun `an agent never decides, whatever it is granted`() {
        val view = h.submit(ann)
        val failure =
            assertFailsWith<ModuleException> {
                h.asCaller(
                    h.agent(manager, manager),
                ) { h.service.decide(view.id, DecideRequest(0, "approve", null)) }
            }
        assertEquals("Approvals.AgentsCannotDecide", code(failure))
        assertEquals(422, failure.type.status)
        assertEquals(0, h.store.state.decisions.size)
    }

    @Test
    @Trait("requirement", "D7")
    fun `a request in a final state is never decided again and its decisions stay`() {
        val h2 = Harness(listOf(Harness.single()))
        val requester = h2.person()
        val m = h2.person("Manager")
        val view = h2.submit(requester)
        h2.decide(m, view.id, 0)
        val failure = assertFailsWith<ModuleException> { h2.decide(m, view.id, 0) }
        assertEquals("Approvals.Requests.NotPending", failure.type.code.value)
        assertEquals(1, h2.store.state.decisions.size)
        assertEquals(ApprovalState.APPROVED, h2.`as`(requester) { h2.service.get(view.id, false) }.state)
    }

    @Test
    @Trait("requirement", "D8")
    @Trait("requirement", "K4")
    fun `a decision policy may refuse a decision with its own code`() {
        val h2 = Harness(listOf(Harness.single()))
        h2.service = h2.build(listOf(DecisionPolicy { if (it.outcome == "approve") "Compliance.Decisions.NotAllowed" else null }))
        val requester = h2.person()
        val m = h2.person("Manager")
        val view = h2.submit(requester)
        val failure = assertFailsWith<ModuleException> { h2.decide(m, view.id, 0) }
        assertEquals("Compliance.Decisions.NotAllowed", code(failure))
        assertEquals(422, failure.type.status)
        assertEquals(0, h2.store.state.decisions.size)
        assertEquals(ApprovalState.REJECTED, h2.decide(m, view.id, 0, "reject", "no").state)
    }

    // ----- delegation

    private val day = java.time.LocalDate.parse("2026-12-14")

    @Test
    @Trait("requirement", "L1")
    fun `a delegation needs an active person other than the delegator, in order and for known flows`() {
        val away = manager
        val delegate = h.person()
        val delegation = h.`as`(away) { h.service.delegate(away, delegate, day, day.plusDays(4), listOf("purchase-request"), false) }
        assertEquals("purchase-request", delegation.flows)
        assertEquals(
            "Approvals.Delegations.Invalid",
            code(
                assertFailsWith<ModuleException> {
                    h.`as`(away) { h.service.delegate(away, away, day, day, null, false) }
                },
            ),
        )
        val gone = h.person().also { h.directory.disable(it) }
        assertEquals(
            "Approvals.Delegations.Invalid",
            code(
                assertFailsWith<ModuleException> {
                    h.`as`(away) { h.service.delegate(away, gone, day, day, null, false) }
                },
            ),
        )
        assertFailsWith<ValidationException> { h.`as`(away) { h.service.delegate(away, delegate, day, day.minusDays(1), null, false) } }
        assertFailsWith<ValidationException> { h.`as`(away) { h.service.delegate(away, delegate, day, day.plusDays(400), null, false) } }
        assertFailsWith<ValidationException> { h.`as`(away) { h.service.delegate(away, delegate, day, day, listOf("nope"), false) } }
    }

    @Test
    @Trait("requirement", "L2")
    fun `a delegate decides in their own name and the decision records on whose behalf`() {
        val h2 = Harness(listOf(Harness.single()))
        val requester = h2.person()
        val away = h2.person("Manager")
        val delegate = h2.person()
        h2.`as`(away) { h2.service.delegate(away, delegate, day, day.plusDays(4), null, false) }
        val view = h2.submit(requester)
        assertEquals(listOf(view.id), h2.`as`(delegate) { h2.service.inbox() }.map { it.requestId })
        assertEquals(away, h2.`as`(delegate) { h2.service.inbox() }.single().onBehalfOf)
        val done = h2.decide(delegate, view.id, 0)
        assertEquals(ApprovalState.APPROVED, done.state)
        assertEquals(delegate, done.decisions.single().decidedBy)
        assertEquals(away, done.decisions.single().onBehalfOf)
    }

    @Test
    @Trait("requirement", "L2")
    fun `a delegation outside its dates or for another flow gives no right, and a delegate's delegate is not followed`() {
        val h2 = Harness(listOf(Harness.single()))
        val requester = h2.person()
        val away = h2.person("Manager")
        val delegate = h2.person()
        val chained = h2.person()
        h2.`as`(away) { h2.service.delegate(away, delegate, day.plusDays(1), day.plusDays(3), null, false) }
        h2.`as`(delegate) { h2.service.delegate(delegate, chained, day, day.plusDays(3), null, false) }
        val view = h2.submit(requester)
        forbidden { h2.decide(delegate, view.id, 0) } // not yet active
        forbidden { h2.decide(chained, view.id, 0) } // chains are not followed
        h2.clock.now = h2.clock.now.plusSeconds(86_400)
        assertEquals(ApprovalState.APPROVED, h2.decide(delegate, view.id, 0).state)
    }

    @Test
    @Trait("requirement", "L3")
    fun `a person removes their own delegation, others' only with the permission`() {
        val delegate = h.person()
        val delegation = h.`as`(manager) { h.service.delegate(manager, delegate, day, day.plusDays(1), null, false) }
        assertFailsWith<com.eolentislabs.eolent.kernel.errors.NotFoundException> {
            h.`as`(ann) { h.service.removeDelegation(delegation.id, false) }
        }
        h.`as`(ann) { h.service.removeDelegation(delegation.id, true) }
        assertEquals(emptyList(), h.`as`(manager) { h.service.delegations(manager, false) })
    }

    // ----- withdrawing and cancelling

    @Test
    @Trait("requirement", "S5")
    fun `the requester withdraws a pending request, anyone else gets 403, a repeat is harmless`() {
        val view = h.submit(ann)
        forbidden { h.`as`(manager) { h.service.withdrawAndCommit(view.id) } }
        h.`as`(ann) { h.service.withdrawAndCommit(view.id) }
        h.`as`(ann) { h.service.withdrawAndCommit(view.id) }
        val after = h.`as`(ann) { h.service.get(view.id, false) }
        assertEquals(ApprovalState.WITHDRAWN, after.state)
        assertEquals(listOf("cancelled", "cancelled"), after.steps.map { it.state })
        assertEquals(1, h.eventsOf("approvals.request.withdrawn").size)
    }

    @Test
    @Trait("requirement", "S5")
    fun `a request that is approved cannot be withdrawn`() {
        val h2 = Harness(listOf(Harness.single()))
        val requester = h2.person()
        val m = h2.person("Manager")
        val view = h2.submit(requester)
        h2.decide(m, view.id, 0)
        assertEquals(
            "Approvals.Requests.NotPending",
            assertFailsWith<ModuleException> {
                h2.`as`(requester) { h2.service.withdrawAndCommit(view.id) }
            }.type.code.value,
        )
    }

    @Test
    @Trait("requirement", "S5")
    @Trait("requirement", "K1")
    fun `the owning module cancels every pending request of a subject with its reason code`() {
        h.submit(ann)
        h.submit(ann, entityId = "43")
        val key = ApprovalSubjectKey("purchasing", "PurchaseRequest", "42")
        val cancelled = h.`as`(ann) { h.unit.run { outbox -> h.service.cancel(outbox, key, "record-deleted") } }
        assertEquals(1, cancelled)
        assertEquals(
            "record-deleted",
            h
                .eventsOf("approvals.request.cancelled")
                .single()
                .data
                .get("reasonCode")
                .asString(),
        )
        assertEquals(0, h.`as`(ann) { h.unit.run { outbox -> h.service.cancel(outbox, key, "record-deleted") } })
        assertFailsWith<ValidationException> { h.`as`(ann) { h.unit.run { outbox -> h.service.cancel(outbox, key, "Bad Code") } } }
        val other = ApprovalSubjectKey("purchasing", "PurchaseRequest", "43")
        assertEquals(ApprovalState.PENDING, h.`as`(ann) { h.service.forSubject(other) }.single().state)
    }

    @Test
    @Trait("requirement", "L3")
    fun `a person delegates only for themselves unless they may manage others`() {
        val day =
            h.clock.now
                .atZone(java.time.ZoneOffset.UTC)
                .toLocalDate()
        val boss = h.person("Manager")
        val delegate = h.person()
        assertFailsWith<PlatformException> {
            h.`as`(delegate) { h.service.delegate(boss, delegate, day, day.plusDays(1), null, false) }
        }
        assertFailsWith<PlatformException> { h.`as`(delegate) { h.service.delegations(boss, false) } }
        assertFailsWith<PlatformException> { h.`as`(delegate) { h.service.delegations(null, false) } }
        assertEquals(0, h.store.state.delegations.size)
        h.`as`(delegate) { h.service.delegate(boss, delegate, day, day.plusDays(1), null, true) }
        assertEquals(1, h.`as`(delegate) { h.service.delegations(null, true) }.size)
    }

    // ----- the inbox and the lists

    @Test
    @Trait("requirement", "N3")
    fun `my approvals lists the requests whose current step waits for the person`() {
        val view = h.submit(ann)
        assertEquals(listOf(view.id), h.`as`(manager) { h.service.inbox() }.map { it.requestId })
        assertEquals(emptyList(), h.`as`(ann) { h.service.inbox() })
        h.decide(manager, view.id, 0, "reject", "no")
        assertEquals(emptyList(), h.`as`(manager) { h.service.inbox() })
    }

    @Test
    @Trait("requirement", "D1")
    fun `a person without the permission lists only their own requests`() {
        h.submit(ann)
        h.submit(manager, entityId = "43")
        assertEquals(1, h.`as`(ann) { h.service.list(RequestFilter(), false, 10, null) }.items.size)
        assertEquals(2, h.`as`(ann) { h.service.list(RequestFilter(), true, 10, null) }.items.size)
        assertEquals(1, h.`as`(ann) { h.service.count(RequestFilter(), false) })
    }

    @Test
    @Trait("requirement", "K2")
    fun `the events name the subject's module, type and id so that the owner reacts without polling`() {
        val one = Harness(listOf(Harness.single()))
        val requester = one.person()
        val approver = one.person("Manager")
        val view = one.submit(requester, entityId = "po-7")
        one.decide(approver, view.id, 0)
        for (type in listOf("approvals.request.submitted", "approvals.request.approved")) {
            val data = one.eventsOf(type).single().data
            assertEquals("purchasing", data.get("subject").get("module").asString(), type)
            assertEquals("PurchaseRequest", data.get("subject").get("entityType").asString(), type)
            assertEquals("po-7", data.get("subject").get("entityId").asString(), type)
        }
    }
}
