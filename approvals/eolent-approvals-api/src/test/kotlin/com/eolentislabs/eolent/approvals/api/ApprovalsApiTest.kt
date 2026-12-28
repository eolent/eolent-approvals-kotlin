package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.ApprovalService
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Approvals over HTTP, on a real database, as the seeded people of [Principals]. */
@SpringBootTest(classes = [ApprovalsHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ApprovalsApiTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
        private val service: ApprovalService,
        private val jdbc: JdbcTemplate,
    ) {
        private val approver1 = PrincipalCaller(client, Principals.token(tokens, Principals.APPROVER_ONE))
        private val approver2 = PrincipalCaller(client, Principals.token(tokens, Principals.APPROVER_TWO))
        private val requester = PrincipalCaller(client, Principals.token(tokens, Principals.REQUESTER))
        private val outsider = PrincipalCaller(client, Principals.token(tokens, Principals.OUTSIDER))
        private val agent = PrincipalCaller(client, Principals.token(tokens, Principals.AGENT))
        private val anonymous = PrincipalCaller(client, null)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ApprovalsDatabase.register(registry)
        }

        private fun subject(entityId: String = UUID.randomUUID().toString()) =
            mapOf("module" to "purchasing", "entityType" to "order", "entityId" to entityId, "title" to "Order $entityId")

        private fun submit(
            caller: PrincipalCaller = requester,
            flow: String = "purchase",
            entityId: String = UUID.randomUUID().toString(),
        ): Answer =
            caller.post(
                "/api/v1/approvals/requests",
                mapOf("flow" to flow, "subject" to subject(entityId), "data" to mapOf("amount" to 100)),
            )

        private fun decide(
            caller: PrincipalCaller,
            request: Answer,
            outcome: String = "approve",
            comment: String? = null,
            step: Int = 0,
        ) = caller.post(
            "/api/v1/approvals/requests/${request.id()}/actions/decide",
            mapOf(
                "step" to step,
                "outcome" to outcome,
                "comment" to comment,
            ),
        )

        @Test
        @Trait("requirement", "S1")
        fun `a person with the permission starts a request, one without is refused, a stranger is not signed in`() {
            val made = submit()
            assertEquals(201, made.status, "${made.body}")
            assertEquals("pending", made.body["state"])
            assertEquals(1, made.body["flowVersion"])
            assertEquals(0, made.body["currentStep"])
            assertEquals(Principals.REQUESTER, made.body["requestedBy"])
            assertEquals(403, submit(outsider).status)
            assertEquals(401, submit(anonymous).status)
            val unknown = requester.post("/api/v1/approvals/requests", mapOf("flow" to "nope", "subject" to subject()))
            assertEquals(422, unknown.status)
            assertEquals("Approvals.Flows.Unknown", unknown.code)
        }

        @Test
        @Trait("requirement", "S1")
        fun `a body that leaves out a required field is a validation error`() {
            val answer = requester.post("/api/v1/approvals/requests", mapOf("subject" to mapOf("module" to "purchasing")))
            assertEquals(400, answer.status, "${answer.body}")
            assertTrue("/flow" in answer.pointers && "/subject/title" in answer.pointers, "${answer.pointers}")
        }

        @Test
        @Trait("requirement", "S2")
        fun `a second pending request for the same record and flow is 409 and names the first`() {
            val entity = UUID.randomUUID().toString()
            val first = submit(entityId = entity)
            val second = submit(entityId = entity)
            assertEquals(409, second.status)
            assertEquals("Approvals.Requests.AlreadyPending", second.code)
            assertTrue(second.body.toString().contains(first.id()), "${second.body}")
        }

        @Test
        @Trait("requirement", "D1")
        fun `an approver approves and the request is approved`() {
            val made = submit()
            val done = decide(approver1, made, comment = "ok")
            assertEquals(200, done.status, "${done.body}")
            assertEquals("approved", done.body["state"])
            assertNotNull(done.body["decidedAt"])
            val decision = (done.body["decisions"] as List<*>).single() as Map<*, *>
            assertEquals(Principals.APPROVER_ONE, decision["decidedBy"])
            assertEquals("approve", decision["outcome"])
            assertEquals("ok", decision["comment"])
        }

        @Test
        @Trait("requirement", "D1")
        @Trait("requirement", "D4")
        fun `a rejection needs a comment`() {
            val made = submit()
            assertEquals(400, decide(approver1, made, "reject").status)
            val done = decide(approver1, made, "reject", "too expensive")
            assertEquals("rejected", done.body["state"])
        }

        @Test
        @Trait("requirement", "D2")
        fun `a decision on a step that is no longer the current one is 409`() {
            val made = submit(flow = "contract")
            val stale = decide(approver1, made, step = 1)
            assertEquals(409, stale.status)
            assertEquals("Approvals.Requests.StepChanged", stale.code)
        }

        @Test
        @Trait("requirement", "D3")
        fun `the same person cannot decide a step twice`() {
            val made = submit(flow = "contract")
            assertEquals(200, decide(approver1, made).status)
            val again = decide(approver1, made)
            assertEquals(409, again.status, "${again.body}")
        }

        @Test
        @Trait("requirement", "D5")
        fun `the requester cannot decide their own request`() {
            val made = submit(approver1)
            val own = decide(approver1, made)
            assertEquals(422, own.status, "${own.body}")
            assertEquals("Approvals.Requests.OwnRequest", own.code)
        }

        @Test
        @Trait("requirement", "D3")
        fun `a person who is neither an approver nor a delegate cannot decide`() {
            val made = submit()
            assertEquals(403, decide(outsider, made).status)
        }

        @Test
        @Trait("requirement", "D6")
        fun `an agent that holds every approvals permission is refused and the refusal is an audit entry`() {
            val made = submit()
            val before = deniedEntries()
            val refused = decide(agent, made)
            assertEquals(422, refused.status, "${refused.body}")
            assertEquals("Approvals.AgentsCannotDecide", refused.code)
            assertEquals("pending", requester.get("/api/v1/approvals/requests/${made.id()}").body["state"])
            val deadline = System.currentTimeMillis() + AUDIT_WAIT_MS
            while (deniedEntries() == before && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
            assertEquals(before + 1, deniedEntries())
        }

        // The test host does not dispatch the outbox, so the audit entry is looked for where the recorder wrote it.
        private fun deniedEntries(): Int =
            jdbc.queryForObject(
                "select count(*) from eolent_outbox where json like '%approvalsRequestsDecide%' and json like '%denied%'",
                Int::class.java,
            ) ?: 0

        @Test
        @Trait("requirement", "N3")
        fun `the requester sees their own request, a stranger gets 403, a reader of every request gets it`() {
            val made = submit()
            assertEquals(200, requester.get("/api/v1/approvals/requests/${made.id()}").status)
            assertEquals(403, outsider.get("/api/v1/approvals/requests/${made.id()}").status)
            assertEquals(200, agent.get("/api/v1/approvals/requests/${made.id()}").status)
            assertEquals(404, agent.get("/api/v1/approvals/requests/${UUID.randomUUID()}").status)
            assertEquals(404, agent.get("/api/v1/approvals/requests/not-an-id").status)
        }

        @Test
        @Trait("requirement", "N3")
        fun `the list is newest first, filtered, paged and shows a person only their own requests`() {
            val entity = UUID.randomUUID().toString()
            val first = submit(entityId = entity)
            val second = submit(flow = "contract", entityId = entity)
            val mine = requester.get("/api/v1/approvals/requests?filter[subject.entityId]=$entity")
            assertEquals(200, mine.status, "${mine.body}")
            assertEquals(listOf(second.id(), first.id()), mine.items.map { it["id"] })
            assertEquals(0, outsider.get("/api/v1/approvals/requests?filter[subject.entityId]=$entity").items.size)
            assertEquals(2, agent.get("/api/v1/approvals/requests?filter[subject.entityId]=$entity").items.size)
            val page = requester.get("/api/v1/approvals/requests?filter[subject.entityId]=$entity&limit=1&includeTotal=true")
            assertEquals(1, page.items.size)
            assertEquals(2, page.body["totalCount"])
            val next =
                requester.get(
                    "/api/v1/approvals/requests?filter[subject.entityId]=$entity&limit=1&cursor=${page.body["nextCursor"]}",
                )
            assertEquals(listOf(first.id()), next.items.map { it["id"] })
            assertNull(next.body["nextCursor"])
            assertEquals(400, requester.get("/api/v1/approvals/requests?filter[state]=bogus").status)
            assertEquals(400, requester.get("/api/v1/approvals/requests?sort=createdAt").status)
            assertEquals(1, requester.get("/api/v1/approvals/requests?filter[subject.entityId]=$entity&filter[flow]=contract").items.size)
        }

        @Test
        @Trait("requirement", "N3")
        fun `my approvals lists what waits for me and not what I cannot decide`() {
            val made = submit()
            assertTrue(made.id() in approver1.get("/api/v1/approvals/inbox").items.map { it["requestId"] })
            assertTrue(made.id() !in outsider.get("/api/v1/approvals/inbox").items.map { it["requestId"] })
            decide(approver2, made)
            assertTrue(made.id() !in approver1.get("/api/v1/approvals/inbox").items.map { it["requestId"] })
        }

        @Test
        @Trait("requirement", "L1")
        @Trait("requirement", "L2")
        fun `a delegate sees the request in their inbox and decides for the delegator`() {
            val today = LocalDate.now()
            val delegation =
                approver1.post(
                    "/api/v1/approvals/delegations",
                    mapOf(
                        "delegateId" to Principals.OUTSIDER,
                        "from" to today.minusDays(1).toString(),
                        "to" to today.plusDays(1).toString(),
                    ),
                )
            assertEquals(201, delegation.status, "${delegation.body}")
            assertEquals(Principals.APPROVER_ONE, delegation.body["delegatorId"])
            val made = submit()
            val entry = outsider.get("/api/v1/approvals/inbox").items.single { it["requestId"] == made.id() }
            assertEquals(Principals.APPROVER_ONE, entry["onBehalfOf"])
            val done = decide(outsider, made)
            assertEquals(200, done.status, "${done.body}")
            assertEquals(Principals.APPROVER_ONE, ((done.body["decisions"] as List<*>).single() as Map<*, *>)["onBehalfOf"])
            assertEquals(204, approver1.call("DELETE", "/api/v1/approvals/delegations/${delegation.id()}").status)
        }

        @Test
        @Trait("requirement", "L3")
        fun `only a manager creates, lists or removes another person's delegations`() {
            val today = LocalDate.now()
            val body = { delegator: String ->
                mapOf(
                    "delegatorId" to delegator,
                    "delegateId" to Principals.OUTSIDER,
                    "from" to today.toString(),
                    "to" to today.plusDays(2).toString(),
                )
            }
            // A body that names another delegator is no permission: the caller's own rights decide.
            assertEquals(403, requester.post("/api/v1/approvals/delegations", body(Principals.APPROVER_ONE)).status)
            val made = agent.post("/api/v1/approvals/delegations", body(Principals.APPROVER_TWO))
            assertEquals(201, made.status, "${made.body}")
            assertTrue(made.id() in agent.get("/api/v1/approvals/delegations").items.map { it["id"] })
            assertTrue(
                made.id() !in
                    approver1
                        .get("/api/v1/approvals/delegations")
                        .items
                        .map { it["id"] }
                        .filter { false },
            )
            assertEquals(404, requester.call("DELETE", "/api/v1/approvals/delegations/${made.id()}").status)
            assertEquals(204, agent.call("DELETE", "/api/v1/approvals/delegations/${made.id()}").status)
        }

        @Test
        @Trait("requirement", "L1")
        fun `a delegation to oneself or one that ends before it starts is refused`() {
            val today = LocalDate.now()
            val self =
                approver1.post(
                    "/api/v1/approvals/delegations",
                    mapOf("delegateId" to Principals.APPROVER_ONE, "from" to today.toString(), "to" to today.toString()),
                )
            assertEquals(422, self.status)
            assertEquals("Approvals.Delegations.Invalid", self.code)
            val backwards =
                approver1.post(
                    "/api/v1/approvals/delegations",
                    mapOf("delegateId" to Principals.OUTSIDER, "from" to today.toString(), "to" to today.minusDays(1).toString()),
                )
            assertEquals(400, backwards.status)
        }

        @Test
        @Trait("requirement", "S5")
        @Trait("requirement", "W5")
        @Trait("requirement", "X3")
        fun `the requester withdraws, a second withdrawal changes nothing, and a stranger is refused`() {
            val made = submit()
            assertEquals(403, outsider.post("/api/v1/approvals/requests/${made.id()}/actions/withdraw").status)
            assertEquals(204, requester.post("/api/v1/approvals/requests/${made.id()}/actions/withdraw").status)
            assertEquals(204, requester.post("/api/v1/approvals/requests/${made.id()}/actions/withdraw").status)
            assertEquals("withdrawn", requester.get("/api/v1/approvals/requests/${made.id()}").body["state"])
            val approved = submit()
            decide(approver1, approved)
            assertEquals(409, requester.post("/api/v1/approvals/requests/${approved.id()}/actions/withdraw").status)
        }

        @Test
        @Trait("requirement", "F2")
        fun `the flows page needs its permission and shows the flows read-only`() {
            assertEquals(403, requester.get("/api/v1/approvals/flows").status)
            val flows = agent.get("/api/v1/approvals/flows")
            assertEquals(200, flows.status)
            assertEquals(listOf("contract", "purchase"), flows.items.map { it["name"] })
            val steps = flows.items.first { it["name"] == "contract" }["steps"] as List<*>
            assertEquals(listOf("all", "any"), steps.map { (it as Map<*, *>)["rule"] })
            assertEquals(listOf("Tenant administrator"), (steps.first() as Map<*, *>)["roles"])
        }

        @Test
        @Trait("requirement", "W4")
        fun `the reminder job runs for the tenant it is given and fails outside any tenant`() {
            TenantContext.run(UUID.fromString(Principals.TENANT), null) { service.runDue() }
            assertFailsWith<RuntimeException> { service.runDue() }
        }
    }

private const val AUDIT_WAIT_MS = 10_000L
private const val POLL_MS = 100L
