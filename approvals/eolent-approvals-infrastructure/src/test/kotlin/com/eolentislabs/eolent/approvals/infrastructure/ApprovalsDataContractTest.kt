package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.approvals.application.RequestFilter
import com.eolentislabs.eolent.approvals.application.RequestPosition
import com.eolentislabs.eolent.approvals.domain.ApprovalAssignment
import com.eolentislabs.eolent.approvals.domain.ApprovalDecision
import com.eolentislabs.eolent.approvals.domain.ApprovalDelegation
import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.approvals.domain.ApprovalStep
import com.eolentislabs.eolent.approvals.domain.RequestStates
import com.eolentislabs.eolent.approvals.domain.StepStates
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the database enforces for the module (hub docs/erd/approvals.md) and what the store answers: every database of the CI
 * matrix runs this contract.
 */
@SpringBootTest(classes = [ApprovalsTestApp::class])
class ApprovalsDataContractTest
    @Autowired
    constructor(
        stores: ApprovalsStores,
        private val unit: UnitOfWork,
        private val jdbc: JdbcTemplate,
    ) {
        private val store = stores.approvals
        private val tenantA = UUID.randomUUID()
        private val tenantB = UUID.randomUUID()
        private val t0 = Instant.parse("2026-12-14T09:00:00Z")

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ApprovalsDatabase.register(registry)
        }

        @BeforeEach
        fun clear() {
            listOf("approvals_decisions", "approvals_assignments", "approvals_steps", "approvals_requests", "approvals_delegations")
                .forEach { jdbc.update("delete from $it") }
        }

        private fun <T> inTenant(
            tenant: UUID = tenantA,
            block: () -> T,
        ): T = TenantContext.run(tenant, Caller(PrincipalKind.USER, UUID.randomUUID(), tenant), block)

        private fun <T> inUnit(
            tenant: UUID = tenantA,
            block: () -> T,
        ): T = inTenant(tenant) { unit.run { block() } }

        private fun request(
            entityId: String = "42",
            flow: String = "purchase",
            minutes: Long = 0,
            requestedBy: UUID = UUID.randomUUID(),
            state: String = RequestStates.PENDING,
        ): ApprovalRequest {
            val id = UUID.randomUUID()
            val r = ApprovalRequest(id, t0.plusSeconds(minutes * 60))
            r.flow = flow
            r.flowVersion = 1
            r.flowSnapshot = """{"steps":[]}"""
            r.subjectModule = "purchasing"
            r.subjectEntityType = "PurchaseRequest"
            r.subjectEntityId = entityId
            r.title = "Laptop"
            r.link = "/purchase-requests/$entityId"
            r.requestedBy = requestedBy
            r.state = state
            if (state == RequestStates.PENDING) {
                r.currentStep = 0
                r.pendingMarker = ApprovalRequest.markerFor(flow, "purchasing", "PurchaseRequest", entityId)
            } else {
                r.pendingMarker = ApprovalRequest.finalMarker(id)
                r.decidedAt = t0
            }
            r.version = "v1"
            r.updatedAt = r.createdAt
            return r
        }

        private fun step(
            r: ApprovalRequest,
            index: Int = 0,
            state: String = StepStates.CURRENT,
        ) = ApprovalStep(UUID.randomUUID(), r.id, index, "step$index").also { it.state = state }

        /** Stores a pending request at its first step with the given assignees. */
        private fun pending(
            entityId: String,
            vararg assignees: UUID,
            tenant: UUID = tenantA,
            minutes: Long = 0,
            flow: String = "purchase",
            configure: (ApprovalStep) -> Unit = {},
        ): Pair<ApprovalRequest, ApprovalStep> {
            val r = request(entityId, flow, minutes)
            val s = step(r).also(configure)
            inUnit(tenant) {
                store.add(r)
                store.add(s)
                assignees.forEach { store.add(ApprovalAssignment(UUID.randomUUID(), r.id, 0, it)) }
            }
            return r to s
        }

        @Test
        @Trait("requirement", "X1")
        fun `a request with its steps, assignments and decisions is stored and read back`() {
            val person = UUID.randomUUID()
            val (r, s) = pending("1", person)
            inUnit {
                val decision = ApprovalDecision(UUID.randomUUID(), r.id, 0, person, null, "approve", "ok", t0)
                store.add(decision)
                s.state = StepStates.APPROVED
                store.save(s)
            }
            inTenant {
                val read = assertNotNull(store.findRequest(r.id))
                assertEquals("purchase", read.flow)
                assertEquals("""{"steps":[]}""", read.flowSnapshot)
                assertEquals(0, read.currentStep)
                assertEquals(t0, read.createdAt)
                assertEquals(listOf(StepStates.APPROVED), store.steps(r.id).map { it.state })
                assertEquals(listOf(person), store.assignments(r.id).map { it.principalId })
                assertEquals(listOf("ok"), store.decisions(r.id).map { it.comment })
            }
        }

        @Test
        @Trait("requirement", "S2")
        fun `a subject has one pending request per flow, any number of final ones, and another tenant has its own`() {
            pending("1")
            assertFailsWith<UniqueViolationException> { inUnit { store.add(request("1")) } }
            inUnit { store.add(request("1", flow = "other")) }
            inUnit(tenantB) { store.add(request("1")) }
            inUnit {
                store.add(request("1", state = RequestStates.APPROVED))
                store.add(request("1", state = RequestStates.REJECTED))
            }
            inTenant {
                assertNotNull(store.findPending(ApprovalRequest.markerFor("purchase", "purchasing", "PurchaseRequest", "1")))
                assertNull(store.findPending(ApprovalRequest.markerFor("purchase", "purchasing", "PurchaseRequest", "2")))
                assertEquals(4, store.findBySubject("purchasing", "PurchaseRequest", "1").size)
            }
        }

        @Test
        @Trait("requirement", "X2")
        fun `two deciders racing cannot both move a request`() {
            val (r, _) = pending("1")
            val ready = CountDownLatch(2)
            val pool = Executors.newFixedThreadPool(2)

            fun mover(state: String) =
                pool.submit<Boolean> {
                    try {
                        inTenant {
                            // The unit may be run again after a conflict: a mover that finds the request already decided gives up,
                            // as the decide use case does.
                            unit.runSerializable {
                                val loaded = assertNotNull(store.findRequest(r.id))
                                ready.countDown()
                                ready.await(10, TimeUnit.SECONDS)
                                if (loaded.state != RequestStates.PENDING) throw ConcurrencyConflictException()
                                loaded.state = state
                                loaded.currentStep = null
                                loaded.pendingMarker = ApprovalRequest.finalMarker(r.id)
                                loaded.decidedAt = t0
                                loaded.version = state
                                store.save(loaded)
                            }
                        }
                        true
                    } catch (_: ConcurrencyConflictException) {
                        false
                    }
                }
            val results = listOf(mover(RequestStates.APPROVED), mover(RequestStates.REJECTED)).map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(1, results.count { it }, "exactly one of the two moves the request")
            val winner = if (results[0]) RequestStates.APPROVED else RequestStates.REJECTED
            inTenant { assertEquals(winner, store.findRequest(r.id)!!.state) }
        }

        @Test
        @Trait("requirement", "D3")
        fun `a person decides a step once and a rejection needs a comment`() {
            val person = UUID.randomUUID()
            val (r, _) = pending("1", person)
            inUnit { store.add(ApprovalDecision(UUID.randomUUID(), r.id, 0, person, null, "approve", null, t0)) }
            assertFailsWith<UniqueViolationException> {
                inUnit { store.add(ApprovalDecision(UUID.randomUUID(), r.id, 0, person, null, "approve", null, t0)) }
            }
            assertFails { inUnit { store.add(ApprovalDecision(UUID.randomUUID(), r.id, 0, UUID.randomUUID(), null, "reject", null, t0)) } }
            assertFails { inUnit { store.add(ApprovalDecision(UUID.randomUUID(), r.id, 0, UUID.randomUUID(), null, "maybe", null, t0)) } }
        }

        @Test
        @Trait("requirement", "D7")
        fun `the checks of the tables hold`() {
            val pendingWithoutStep = request("9").also { it.currentStep = null }
            assertFails { inUnit { store.add(pendingWithoutStep) } }
            val finalWithStep = request("9", state = RequestStates.APPROVED).also { it.currentStep = 0 }
            assertFails { inUnit { store.add(finalWithStep) } }
            val me = UUID.randomUUID()
            assertFails {
                inUnit {
                    store.add(
                        ApprovalDelegation(
                            UUID.randomUUID(),
                            me,
                            me,
                            t0.atZone(java.time.ZoneOffset.UTC).toLocalDate(),
                            t0.atZone(java.time.ZoneOffset.UTC).toLocalDate(),
                            null,
                            t0,
                        ),
                    )
                }
            }
            val day = LocalDate.of(2026, 12, 14)
            assertFails {
                inUnit {
                    store.add(
                        ApprovalDelegation(UUID.randomUUID(), me, UUID.randomUUID(), day, day.minusDays(1), null, t0),
                    )
                }
            }
        }

        @Test
        @Trait("requirement", "L1")
        fun `delegations are stored, listed, removed, and only the active ones count for a day`() {
            val boss = UUID.randomUUID()
            val delegate = UUID.randomUUID()
            val today = LocalDate.of(2026, 12, 14)
            val current =
                ApprovalDelegation(UUID.randomUUID(), boss, delegate, today.minusDays(1), today.plusDays(2), "purchase,travel", t0)
            val past = ApprovalDelegation(UUID.randomUUID(), boss, delegate, today.minusDays(9), today.minusDays(5), null, t0)
            val future = ApprovalDelegation(UUID.randomUUID(), boss, delegate, today.plusDays(3), today.plusDays(9), null, t0)
            val other = ApprovalDelegation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), today, today, null, t0)
            inUnit { listOf(current, past, future, other).forEach(store::add) }
            inTenant {
                assertEquals(listOf(current.id), store.activeDelegationsTo(delegate, today).map { it.id })
                assertEquals("purchase,travel", store.findDelegation(current.id)!!.flows)
                assertEquals(listOf(current.id, future.id), store.delegations(boss, today).map { it.id })
                assertEquals(3, store.delegations(null, today).size)
                assertEquals(4, store.delegations(null, today.minusDays(30)).size)
            }
            inUnit { store.remove(store.findDelegation(current.id)!!) }
            inTenant { assertNull(store.findDelegation(current.id)) }
            inTenant(tenantB) { assertNull(store.findDelegation(future.id)) }
        }

        @Test
        fun `lists are newest first, filtered, counted and paged by a position`() {
            val ann = UUID.randomUUID()
            val rs = (1..5).map { request("e$it", minutes = it.toLong(), requestedBy = if (it % 2 == 0) ann else UUID.randomUUID()) }
            inUnit {
                rs.forEach { store.add(it) }
                store.add(request("done", flow = "travel", minutes = 9, state = RequestStates.APPROVED))
            }
            inTenant {
                val all = store.list(RequestFilter(), 10, null)
                assertEquals(6, all.items.size)
                assertEquals(false, all.hasMore)
                assertEquals("done", all.items.first().subjectEntityId)
                val first = store.list(RequestFilter(state = RequestStates.PENDING), 2, null)
                assertEquals(listOf("e5", "e4"), first.items.map { it.subjectEntityId })
                assertTrue(first.hasMore)
                val last = first.items.last()
                val second = store.list(RequestFilter(state = RequestStates.PENDING), 2, RequestPosition(last.createdAt, last.id))
                assertEquals(listOf("e3", "e2"), second.items.map { it.subjectEntityId })
                assertEquals(5, store.count(RequestFilter(state = RequestStates.PENDING)))
                assertEquals(1, store.count(RequestFilter(flow = "travel")))
                assertEquals(2, store.count(RequestFilter(requestedBy = ann)))
                assertEquals(1, store.count(RequestFilter(subjectEntityId = "e3")))
                assertEquals(6, store.count(RequestFilter(subjectModule = "purchasing", subjectEntityType = "PurchaseRequest")))
                assertEquals(0, store.count(RequestFilter(subjectModule = "other")))
            }
            inTenant(tenantB) { assertEquals(0, store.list(RequestFilter(), 10, null).items.size) }
        }

        @Test
        @Trait("requirement", "N3")
        fun `the inbox has a request once, for an assignee who has not decided or a delegate the delegation covers`() {
            val me = UUID.randomUUID()
            val boss = UUID.randomUUID()
            val stranger = UUID.randomUUID()
            val today = LocalDate.of(2026, 12, 14)
            val (direct, _) = pending("direct", me, minutes = 1)
            val (both, _) = pending("both", me, boss, minutes = 2)
            val (viaBoss, _) = pending("via", boss, minutes = 3)
            val (otherFlow, _) = pending("travel", boss, minutes = 4, flow = "travel")
            pending("not-mine", stranger, minutes = 5)
            val (decided, _) = pending("decided", me, minutes = 6)
            inUnit {
                store.assignments(decided.id).single().also {
                    it.approved = true
                    store.save(it)
                }
                store.add(ApprovalDelegation(UUID.randomUUID(), boss, me, today, today.plusDays(1), "purchase", t0))
            }
            inTenant {
                val inbox = store.inbox(me, today)
                assertEquals(listOf(direct.id, both.id, viaBoss.id), inbox.map { it.request.id })
                assertEquals(listOf(null, null, boss), inbox.map { it.onBehalfOf })
                assertTrue(inbox.none { it.request.id == otherFlow.id })
                assertEquals(listOf("step0", "step0", "step0"), inbox.map { it.step.name })
                assertEquals(
                    emptyList(),
                    store.inbox(me, today.plusDays(5)).map { it.request.id }.filter { it != direct.id && it != both.id },
                )
            }
            inTenant(tenantB) { assertEquals(emptyList(), store.inbox(me, today)) }
        }

        @Test
        @Trait("requirement", "W4")
        fun `the due steps are the current ones with a due reminder or a due fallback, by deadline, at most the limit`() {
            val now = t0.plusSeconds(3600)
            val soon = now.plusSeconds(60)
            val reminder =
                pending("r", minutes = 1) {
                    it.dueAt = now.plusSeconds(7200)
                    it.nextReminderAt = now.minusSeconds(10)
                }.second
            val overdueWithFallback =
                pending("o", minutes = 2) {
                    it.dueAt = now.minusSeconds(100)
                    it.escalates = true
                }.second
            val overdueSooner =
                pending("o2", minutes = 3) {
                    it.dueAt = now.minusSeconds(500)
                    it.escalates = true
                }.second
            pending("plain", minutes = 4) { it.dueAt = now.minusSeconds(900) }
            pending("escalated", minutes = 5) {
                it.dueAt = now.minusSeconds(900)
                it.escalates = true
                it.escalatedAt = now.minusSeconds(5)
            }
            pending("later", minutes = 6) {
                it.dueAt = soon
                it.nextReminderAt = soon
                it.escalates = true
            }
            val noDeadline = pending("nd", minutes = 8) { it.nextReminderAt = now.minusSeconds(1) }.second
            pending("waiting", minutes = 7) {
                it.state = StepStates.WAITING
                it.dueAt = now.minusSeconds(900)
                it.escalates = true
            }
            inTenant {
                val due = store.dueSteps(now, 10)
                assertEquals(listOf(overdueSooner.id, overdueWithFallback.id, reminder.id, noDeadline.id), due.map { it.id })
                assertEquals(listOf(overdueSooner.id), store.dueSteps(now, 1).map { it.id })
                assertTrue(due.first().escalates)
            }
            inTenant(tenantB) { assertEquals(emptyList(), store.dueSteps(now, 10)) }
        }

        @Test
        @Trait("requirement", "X2")
        fun `a request that changed since it was loaded cannot be saved from the old copy`() {
            val (r, _) = pending("1")
            val old = inTenant { assertNotNull(store.findRequest(r.id)) }
            inUnit {
                val current = assertNotNull(store.findRequest(r.id))
                current.version = "v2"
                store.save(current)
            }
            old.version = "v3"
            assertFailsWith<ConcurrencyConflictException> { inUnit { store.save(old) } }
        }

        @Test
        @Trait("requirement", "A2")
        @Trait("requirement", "X2")
        fun `another tenant sees none of it`() {
            val (r, _) = pending("1", UUID.randomUUID())
            inTenant(tenantB) {
                assertNull(store.findRequest(r.id))
                assertEquals(emptyList(), store.steps(r.id))
                assertEquals(emptyList(), store.assignments(r.id))
                assertEquals(0, store.count(RequestFilter()))
                assertNull(store.findPending(r.pendingMarker))
            }
        }
    }
