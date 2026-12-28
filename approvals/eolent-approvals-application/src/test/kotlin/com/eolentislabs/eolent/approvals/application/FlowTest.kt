package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition
import com.eolentislabs.eolent.approvals.contracts.StepApprovers
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowTest {
    private fun step(
        name: String = "manager",
        approvers: StepApprovers = StepApprovers.ofRoles("Manager"),
        deadline: Int? = null,
        before: Duration? = null,
        every: Duration? = null,
        escalation: StepApprovers? = null,
        calendar: String = "workingDays",
    ) = ApprovalStepDefinition(
        name,
        approvers,
        deadlineWorkingDays = deadline,
        remindBefore = before,
        remindEvery = every,
        escalation = escalation,
        calendar = calendar,
    )

    private fun problems(vararg flows: ApprovalFlow): String =
        assertFailsWith<IllegalStateException> { FlowRegistry(flows.toList()) }.message!!

    @Test
    @Trait("requirement", "F1")
    fun `a valid flow is registered and its highest version is the current one`() {
        val registry =
            FlowRegistry(
                listOf(
                    ApprovalFlow("purchase-request", 1, listOf(step())),
                    ApprovalFlow("purchase-request", 2, listOf(step(), step("finance"))),
                ),
            )
        assertEquals(2, registry.find("purchase-request")!!.version)
        assertNull(registry.find("other"))
    }

    @Test
    @Trait("requirement", "F1")
    fun `a flow with no step, a step with no approvers or a duplicate step name stops the start with every problem`() {
        val message =
            problems(
                ApprovalFlow("empty", 1, emptyList()),
                ApprovalFlow("nobody", 1, listOf(step(approvers = StepApprovers()))),
                ApprovalFlow("twice", 1, listOf(step(), step())),
            )
        assertTrue("flow \"empty\" needs one to 10 steps" in message, message)
        assertTrue("step \"manager\" of flow \"nobody\" has no approvers" in message, message)
        assertTrue("flow \"twice\" has two steps named \"manager\"" in message, message)
    }

    @Test
    @Trait("requirement", "F1")
    fun `a reminder or an escalation needs a deadline and a flow name is lower-case and hyphenated`() {
        val message =
            problems(
                ApprovalFlow("Bad Name", 1, listOf(step())),
                ApprovalFlow("reminder", 1, listOf(step(before = Duration.ofDays(1)))),
                ApprovalFlow("escalation", 1, listOf(step(escalation = StepApprovers.ofRoles("Director")))),
                ApprovalFlow("every", 1, listOf(step(deadline = 2, every = Duration.ofHours(1)))),
                ApprovalFlow("calendar", 1, listOf(step(deadline = 2, calendar = "workingDays:XX"))),
                ApprovalFlow("version", 0, listOf(step())),
            )
        assertTrue("flow name \"Bad Name\"" in message, message)
        assertTrue("step \"manager\" of flow \"reminder\" has a reminder or an escalation but no deadline" in message, message)
        assertTrue("step \"manager\" of flow \"escalation\" has a reminder or an escalation but no deadline" in message, message)
        assertTrue("has remindEvery but no remindBefore" in message, message)
        assertTrue("which is not one of workingDays, workingDays:CZ, workingDays:US" in message, message)
        assertTrue("flow \"version\" needs a version of 1 or more" in message, message)
    }

    @Test
    @Trait("requirement", "F1")
    fun `the same flow version registered twice is refused`() {
        assertTrue("registered more than once" in problems(ApprovalFlow("a", 1, listOf(step())), ApprovalFlow("a", 1, listOf(step()))))
    }

    @Test
    @Trait("requirement", "F3")
    fun `a snapshot carries the steps and reads back unchanged, with no code in it`() {
        val flow =
            ApprovalFlow(
                "purchase-request",
                3,
                listOf(
                    step(),
                    step(
                        "finance",
                        StepApprovers.ofNamedUsers("Tester.Finance").andRoles("Finance"),
                        3,
                        Duration.ofDays(1),
                        Duration.ofHours(6),
                        StepApprovers.ofRoles("Director"),
                    ),
                ),
            )
        val snapshot = FlowRegistry.snapshot(flow)
        val json = FlowRegistry.write(snapshot)
        assertEquals(snapshot, FlowRegistry.read(json))
        assertEquals(86_400L, snapshot.steps[1].remindBeforeSeconds)
        assertEquals(21_600L, snapshot.steps[1].remindEverySeconds)
        assertTrue(snapshot.steps[1].hasEscalation)
        assertEquals(listOf("Director"), snapshot.steps[1].escalationRoles)
        assertTrue("\"hasEscalation\":true" in json, json)
    }

    private val weekdays = Harness.WEEKDAYS
    private val utc = ZoneId.of("UTC")

    @Test
    @Trait("requirement", "W1")
    fun `a deadline is the end of the n-th working day after the day the step started`() {
        // Monday 14 December 2026, three working days: Tuesday, Wednesday, Thursday.
        val due = Deadlines.dueAt(Instant.parse("2026-12-14T09:00:00Z"), 3, "workingDays", utc, weekdays)
        assertEquals(Instant.parse("2026-12-17T23:59:59.999999Z"), due)
    }

    @Test
    @Trait("requirement", "W1")
    fun `weekends are skipped and a step without a deadline has none`() {
        // Friday 18 December, one working day: Monday 21 December.
        assertEquals(
            Instant.parse("2026-12-21T23:59:59.999999Z"),
            Deadlines.dueAt(Instant.parse("2026-12-18T09:00:00Z"), 1, "workingDays", utc, weekdays),
        )
        assertNull(Deadlines.dueAt(Instant.parse("2026-12-18T09:00:00Z"), null, "workingDays", utc, weekdays))
    }

    @Test
    @Trait("requirement", "W1")
    fun `the deadline ends at midnight in the tenant's time zone`() {
        val prague = ZoneId.of("Europe/Prague")
        // 14 December 23:30 UTC is already Tuesday the 15th in Prague; one working day later is Wednesday the 16th,
        // 23:59:59.999999 Prague (UTC+1).
        assertEquals(
            Instant.parse("2026-12-16T22:59:59.999999Z"),
            Deadlines.dueAt(Instant.parse("2026-12-14T23:30:00Z"), 1, "workingDays", prague, weekdays),
        )
    }

    @Test
    @Trait("requirement", "W1")
    fun `holidays of the calendar are skipped, an unknown time zone is UTC`() {
        val holiday = LocalDate.parse("2026-12-15")
        val days =
            com.eolentislabs.eolent.approvals.application
                .WorkingDays { _, d -> d.dayOfWeek.value <= 5 && d != holiday }
        assertEquals(
            Instant.parse("2026-12-16T23:59:59.999999Z"),
            Deadlines.dueAt(Instant.parse("2026-12-14T09:00:00Z"), 1, "workingDays:CZ", utc, days),
        )
        assertEquals(java.time.ZoneOffset.UTC, Deadlines.zone("Not/AZone"))
        assertEquals(java.time.ZoneOffset.UTC, Deadlines.zone(""))
        assertEquals(ZoneId.of("Europe/Prague"), Deadlines.zone(" Europe/Prague "))
    }
}
