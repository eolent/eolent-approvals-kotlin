package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalState
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JobAndMailTest {
    private val h = Harness()
    private val ann = h.person(email = "ann@example.com")
    private val manager = h.person("Manager", email = "manager@example.com")
    private val finance1 = h.person(email = "finance1@example.com")
    private val finance2 = h.person(email = "finance2@example.com")
    private val director = h.person("Director", email = "director@example.com")

    /** The request at its finance step, which started on Monday 14 December 09:00 and is due Thursday 17 December. */
    private fun atFinance(): UUID {
        h.set("Tester.Finance", "$finance1,$finance2")
        val view = h.submit(ann, data = h.json("""{"amount": 987654}"""))
        return h.decide(manager, view.id, 0).id
    }

    private fun runJob(): Int = h.`as`(manager) { h.service.runDue() }

    private fun at(instant: String) {
        h.clock.now = Instant.parse(instant)
    }

    private fun mailTo(address: String) = h.mail.queued.filter { address in it.to }

    // ----- e-mail

    @Test
    @Trait("requirement", "N1")
    fun `the assignees are mailed when a step becomes current, in plain text and simple html, with the link`() {
        h.set("Approvals.BaseUrl", "https://app.example.com/")
        h.submit(ann)
        val message = mailTo("manager@example.com").single()
        assertEquals("Approval needed: Laptop for Ann", message.subject)
        assertTrue("Your decision is needed on \"Laptop for Ann\" (purchase-request), step \"manager\"." in message.text, message.text)
        assertTrue(message.text.endsWith("https://app.example.com/purchase-requests/42"), message.text)
        assertTrue(message.html!!.startsWith("<p>") && "&quot;Laptop for Ann&quot;" in message.html!!, message.html)
        assertFalse("<img" in message.html!!)
    }

    @Test
    @Trait("requirement", "N1")
    fun `a relative link is left out while no base address is set, and the message carries no record data`() {
        h.submit(ann, data = h.json("""{"amount": 987654, "secret": "s3cr3t"}"""))
        val message = mailTo("manager@example.com").single()
        assertFalse("purchase-requests/42" in message.text)
        assertFalse("987654" in message.text || "s3cr3t" in message.text || "987654" in message.html!!)
    }

    @Test
    @Trait("requirement", "N1")
    fun `the requester is told the outcome and a person with no address is not mailed`() {
        val silent = h.person("Manager", email = "")
        h.directory.contacts[silent] =
            com.eolentislabs.eolent.identity.contracts
                .PrincipalContact(silent, null, "No address")
        h.set("Tester.Finance", "$finance1")
        val view = h.submit(ann)
        assertEquals(1, h.mail.queued.size) // only the manager with an address; the person without one is skipped
        h.decide(manager, view.id, 0, "reject", "no budget")
        val told = mailTo("ann@example.com").single()
        assertTrue(told.subject.startsWith("Rejected: Laptop for Ann"))
        assertTrue("no budget" in told.text)
    }

    @Test
    @Trait("requirement", "N2")
    fun `each message has its own key that holds no identifier of a person, and a rolled back change sends nothing`() {
        h.submit(ann)
        val keys = h.mail.queued.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        keys.forEach { key ->
            assertTrue(Regex("approvals:stepstarted:[0-9a-f]{32}:0:0:[0-9a-f]{24}").matches(key), key)
            assertFalse(listOf(ann, manager, finance1).any { it.toString().replace("-", "") in key })
        }
        h.set("Tester.Finance", "")
        val before = h.mail.queued.size
        val view =
            h.store.state.requests.values
                .single()
        assertFails { h.decide(manager, view.id, 0) } // the finance step has nobody: refused and rolled back
        assertEquals(before, h.mail.queued.size)
    }

    // ----- reminders and escalation

    @Test
    @Trait("requirement", "W1")
    fun `the finance step gets its deadline and first reminder when it becomes current`() {
        val id = atFinance()
        val step = h.store.steps(id)[1]
        assertEquals(Instant.parse("2026-12-17T23:59:59.999999Z"), step.dueAt)
        assertEquals(Instant.parse("2026-12-16T23:59:59.999999Z"), step.nextReminderAt)
    }

    @Test
    @Trait("requirement", "W2")
    fun `a reminder goes to the assignees who have not decided, first before the deadline, then every interval`() {
        val id = atFinance()
        h.mail.queued.clear()
        at("2026-12-15T12:00:00Z")
        assertEquals(0, runJob())
        assertEquals(0, h.mail.queued.size)
        h.decide(finance1, id, 1) // finance1 approved already
        at("2026-12-17T00:00:00Z")
        assertEquals(1, runJob())
        val first = h.mail.queued.single()
        assertEquals(listOf("finance2@example.com"), first.to)
        assertTrue(first.subject.startsWith("Reminder: approval needed for Laptop for Ann"))
        assertTrue("2026-12-17 23:59 UTC" in first.text, first.text)
        at("2026-12-17T06:00:01Z")
        assertEquals(1, runJob())
        assertEquals(2, h.mail.queued.size)
    }

    @Test
    @Trait("requirement", "W2")
    fun `a step that becomes current after the first reminder time gets one reminder at the next run, not several`() {
        // One working day to decide, a reminder due three days before the deadline: already past when the step starts.
        val late =
            Harness(
                listOf(
                    com.eolentislabs.eolent.approvals.contracts.ApprovalFlow(
                        "late",
                        1,
                        listOf(
                            com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition(
                                "manager",
                                com.eolentislabs.eolent.approvals.contracts.StepApprovers
                                    .ofRoles("Manager"),
                                deadlineWorkingDays = 1,
                                remindBefore = Duration.ofDays(3),
                                remindEvery = Duration.ofHours(6),
                            ),
                        ),
                    ),
                ),
            )
        val requester = late.person()
        val boss = late.person("Manager", email = "boss@example.com")
        val id = late.submit(requester, "late").id
        late.mail.queued.clear()
        assertEquals(1, late.`as`(boss) { late.service.runDue() })
        assertEquals(1, late.mail.queued.size)
        assertEquals(1, late.store.steps(id)[0].remindersSent)
        assertEquals(0, late.`as`(boss) { late.service.runDue() })
        assertEquals(1, late.mail.queued.size)
    }

    @Test
    @Trait("requirement", "W2")
    fun `at most ten reminders go out for a step`() {
        val id = atFinance()
        h.mail.queued.clear()
        var now = Instant.parse("2026-12-17T00:00:00Z")
        repeat(14) {
            h.clock.now = now
            runJob()
            now = now.plus(Duration.ofHours(7))
        }
        assertEquals(10, h.store.steps(id)[1].remindersSent)
        assertEquals(10, h.mail.queued.count { it.subject.startsWith("Reminder") && "finance1@example.com" in it.to })
    }

    @Test
    @Trait("requirement", "W3")
    @Trait("requirement", "W4")
    fun `after the deadline the fallback is added once, announced once, and a second run does nothing`() {
        val id = atFinance()
        at("2026-12-18T01:00:00Z")
        h.mail.queued.clear()
        assertEquals(1, runJob())
        val escalated = h.eventsOf("approvals.step.escalated").single()
        assertEquals(1, escalated.data.get("addedCount").asInt())
        assertEquals("finance", escalated.data.get("step").asString())
        assertNotNull(h.store.steps(id)[1].escalatedAt)
        val assignments = h.store.assignments(id).filter { it.stepIndex == 1 }
        assertEquals(3, assignments.size)
        assertEquals(listOf(director), assignments.filter { it.source == "fallback" }.map { it.principalId })
        assertEquals(1, h.mail.queued.count { it.subject.startsWith("Approval overdue") && "director@example.com" in it.to })
        runJob()
        assertEquals(1, h.eventsOf("approvals.step.escalated").size)
        assertEquals(1, h.mail.queued.count { it.subject.startsWith("Approval overdue") })
    }

    @Test
    @Trait("requirement", "W3")
    fun `a person who is already assigned keeps the assignment and is not counted again`() {
        h.set("Tester.Finance", "$finance1,$director")
        val view = h.submit(ann)
        val id = h.decide(manager, view.id, 0).id
        at("2026-12-18T01:00:00Z")
        runJob()
        assertEquals(
            0,
            h
                .eventsOf("approvals.step.escalated")
                .single()
                .data
                .get("addedCount")
                .asInt(),
        )
        assertEquals(2, h.store.assignments(id).count { it.stepIndex == 1 })
    }

    @Test
    @Trait("requirement", "W3")
    fun `under all one approval of the escalated fallback unblocks the step, and the original assignees may still decide`() {
        val id = atFinance()
        at("2026-12-18T01:00:00Z")
        runJob()
        assertEquals(ApprovalState.APPROVED, h.decide(director, id, 1).state)

        val other = Harness()
        val requester = other.person()
        val boss = other.person("Manager")
        val f1 = other.person()
        val f2 = other.person()
        val dir = other.person("Director")
        other.set("Tester.Finance", "$f1,$f2")
        val second = other.decide(boss, other.submit(requester).id, 0).id
        other.clock.now = Instant.parse("2026-12-24T00:00:00Z")
        other.`as`(boss) { other.service.runDue() }
        assertEquals(ApprovalState.PENDING, other.decide(f1, second, 1).state)
        assertEquals(ApprovalState.APPROVED, other.decide(f2, second, 1).state)
        assertTrue(dir != f1)
    }

    @Test
    @Trait("requirement", "W3")
    fun `a rejection by the fallback rejects the request`() {
        val id = atFinance()
        at("2026-12-18T01:00:00Z")
        runJob()
        assertEquals(ApprovalState.REJECTED, h.decide(director, id, 1, "reject", "late").state)
    }

    @Test
    @Trait("requirement", "W4")
    fun `running the job again at the same moment sends nothing twice`() {
        atFinance()
        at("2026-12-17T00:00:00Z")
        h.mail.queued.clear()
        runJob()
        val sent = h.mail.queued.size
        assertTrue(sent > 0)
        assertEquals(0, runJob())
        assertEquals(sent, h.mail.queued.size)
    }

    @Test
    @Trait("requirement", "W4")
    fun `a step that fails in the job does not hold back the others, and is tried again on the next run`() {
        val first = atFinance()
        val second = h.decide(manager, h.submit(ann, entityId = "43").id, 0).id
        at("2026-12-17T00:00:00Z")
        h.mail.queued.clear()
        h.mail.failWhen = { first.toString().replace("-", "") in it.key }
        assertEquals(1, runJob())
        assertEquals(1, h.store.steps(second)[1].remindersSent)
        assertEquals(0, h.store.steps(first)[1].remindersSent)
        h.mail.failWhen = { false }
        assertEquals(1, runJob())
        assertEquals(1, h.store.steps(first)[1].remindersSent)
    }

    @Test
    @Trait("requirement", "W4")
    fun `the limits of the module must be at least one`() {
        assertFailsWith<IllegalArgumentException> { ApprovalsOptions(maxRemindersPerStep = 0) }
        assertFailsWith<IllegalArgumentException> { ApprovalsOptions(maxStepsPerRun = 0) }
    }

    @Test
    @Trait("requirement", "W4")
    fun `an overdue step with no escalation and no reminder is not handed to the job again and again`() {
        val plain =
            Harness(
                listOf(
                    com.eolentislabs.eolent.approvals.contracts.ApprovalFlow(
                        "plain",
                        1,
                        listOf(
                            com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition(
                                "manager",
                                com.eolentislabs.eolent.approvals.contracts.StepApprovers
                                    .ofRoles("Manager"),
                                deadlineWorkingDays = 1,
                            ),
                        ),
                    ),
                ),
            )
        val requester = plain.person()
        val boss = plain.person("Manager")
        plain.submit(requester, "plain")
        plain.clock.now = Instant.parse("2026-12-30T00:00:00Z")
        assertEquals(emptyList(), plain.store.dueSteps(plain.clock.now, 10))
        assertEquals(0, plain.`as`(boss) { plain.service.runDue() })
    }

    @Test
    @Trait("requirement", "W5")
    fun `a request that is withdrawn, rejected or approved sends no further reminders`() {
        val id = atFinance()
        h.`as`(ann) { h.service.withdrawAndCommit(id) }
        at("2026-12-19T00:00:00Z")
        h.mail.queued.clear()
        assertEquals(0, runJob())
        assertEquals(0, h.mail.queued.size)
        assertEquals(0, h.eventsOf("approvals.step.escalated").size)
    }

    @Test
    @Trait("requirement", "W5")
    fun `no reminder goes out after the step is decided`() {
        val id = atFinance()
        h.decide(finance1, id, 1)
        h.decide(finance2, id, 1)
        at("2026-12-19T00:00:00Z")
        h.mail.queued.clear()
        assertEquals(0, runJob())
    }
}
