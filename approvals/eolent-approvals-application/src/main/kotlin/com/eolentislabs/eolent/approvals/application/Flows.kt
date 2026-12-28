package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.ApprovalStepDefinition
import com.eolentislabs.eolent.approvals.contracts.ApproverRule
import com.eolentislabs.eolent.approvals.domain.StepRules
import com.eolentislabs.eolent.kernel.jobs.BuiltInCalendars
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The steps a request runs on, stored with it as JSON so it never depends on old code being present (PRD F3). No lambdas,
 * no data.
 */
public data class FlowSnapshot(
    val name: String,
    val version: Int,
    val steps: List<StepSnapshot>,
)

/** One step of a [FlowSnapshot]. */
@Suppress("LongParameterList") // One property per column of the snapshot of the ERD.
public data class StepSnapshot(
    val name: String,
    val rule: String,
    val hasSkipCondition: Boolean,
    val deadlineWorkingDays: Int?,
    val calendar: String,
    val remindBeforeSeconds: Long?,
    val remindEverySeconds: Long?,
    val roles: List<String>,
    val namedUserSettings: List<String>,
    val escalationRoles: List<String>,
    val escalationNamedUserSettings: List<String>,
    val hasEscalation: Boolean,
)

/**
 * The flows that the application registered, checked once at start-up (PRD F1). A problem stops the application with one
 * message that lists them all. The highest version of a name is the current one.
 */
public class FlowRegistry(
    flows: Collection<ApprovalFlow>,
) {
    private val current: Map<String, ApprovalFlow>

    init {
        val problems = mutableListOf<String>()
        flows.forEach { FlowChecks.check(it, problems) }
        flows.groupBy { it.name to it.version }.filterValues { it.size > 1 }.keys.forEach { (name, version) ->
            problems += "flow \"$name\" version $version is registered more than once"
        }
        check(problems.isEmpty()) { "The approval flows are not valid: ${problems.joinToString("; ")}." }
        current = flows.groupBy { it.name }.mapValues { (_, versions) -> versions.maxBy { it.version } }
    }

    /** The current version of every flow. */
    public val all: Collection<ApprovalFlow> get() = current.values

    /** The current version of the flow, or null. */
    public fun find(name: String): ApprovalFlow? = current[name]

    public companion object {
        /** The most steps a flow may have. */
        public const val MAX_STEPS: Int = 10

        private val mapper = JsonMapper.builder().build()

        /** The snapshot of [flow]. */
        public fun snapshot(flow: ApprovalFlow): FlowSnapshot =
            FlowSnapshot(
                flow.name,
                flow.version,
                flow.steps.map { s ->
                    StepSnapshot(
                        name = s.name,
                        rule = if (s.rule == ApproverRule.ALL) StepRules.ALL else StepRules.ANY,
                        hasSkipCondition = s.skipWhen != null,
                        deadlineWorkingDays = s.deadlineWorkingDays,
                        calendar = s.calendar,
                        remindBeforeSeconds = s.remindBefore?.seconds,
                        remindEverySeconds = s.remindEvery?.seconds,
                        roles = s.approvers.roles,
                        namedUserSettings = s.approvers.namedUserSettings,
                        escalationRoles = s.escalation?.roles.orEmpty(),
                        escalationNamedUserSettings = s.escalation?.namedUserSettings.orEmpty(),
                        hasEscalation = s.escalation != null,
                    )
                },
            )

        /** Writes [snapshot] as the JSON stored with the request (the camelCase names of eolent-dotnet's). */
        public fun write(snapshot: FlowSnapshot): String {
            val root = mapper.createObjectNode()
            root.put("name", snapshot.name)
            root.put("version", snapshot.version)
            val steps = root.putArray("steps")
            snapshot.steps.forEach { step ->
                val node = steps.addObject()
                node.put("name", step.name)
                node.put("rule", step.rule)
                node.put("hasSkipCondition", step.hasSkipCondition)
                node.put("deadlineWorkingDays", step.deadlineWorkingDays)
                node.put("calendar", step.calendar)
                node.put("remindBeforeSeconds", step.remindBeforeSeconds)
                node.put("remindEverySeconds", step.remindEverySeconds)
                strings(node.putArray("roles"), step.roles)
                strings(node.putArray("namedUserSettings"), step.namedUserSettings)
                strings(node.putArray("escalationRoles"), step.escalationRoles)
                strings(node.putArray("escalationNamedUserSettings"), step.escalationNamedUserSettings)
                node.put("hasEscalation", step.hasEscalation)
            }
            return mapper.writeValueAsString(root)
        }

        /** Reads a snapshot written by [write]. */
        public fun read(json: String): FlowSnapshot {
            val root = mapper.readTree(json)
            check(root.isObject && root.has("steps")) { "The flow snapshot of a request is empty." }
            return FlowSnapshot(
                root.get("name").asString(),
                root.get("version").asInt(),
                items(root.get("steps")).map { step(it) },
            )
        }

        private fun step(node: JsonNode): StepSnapshot =
            StepSnapshot(
                name = node.get("name").asString(),
                rule = node.get("rule").asString(),
                hasSkipCondition = node.get("hasSkipCondition").asBoolean(),
                deadlineWorkingDays = node.optionalInt("deadlineWorkingDays"),
                calendar = node.get("calendar").asString(),
                remindBeforeSeconds = node.optionalLong("remindBeforeSeconds"),
                remindEverySeconds = node.optionalLong("remindEverySeconds"),
                roles = node.strings("roles"),
                namedUserSettings = node.strings("namedUserSettings"),
                escalationRoles = node.strings("escalationRoles"),
                escalationNamedUserSettings = node.strings("escalationNamedUserSettings"),
                hasEscalation = node.get("hasEscalation").asBoolean(),
            )

        // JsonNode is an Iterable of its elements; Jackson 3 also has a map(Function) of its own that would be picked.
        private fun items(node: JsonNode): List<JsonNode> = (node as Iterable<JsonNode>).toList()

        private fun JsonNode.optionalInt(name: String): Int? = get(name)?.takeUnless { it.isNull }?.asInt()

        private fun JsonNode.optionalLong(name: String): Long? = get(name)?.takeUnless { it.isNull }?.asLong()

        private fun JsonNode.strings(name: String): List<String> = get(name)?.let { items(it) }.orEmpty().map { it.asString() }

        private fun strings(
            array: ArrayNode,
            values: List<String>,
        ) {
            values.forEach { array.add(it) }
        }
    }
}

private object FlowChecks {
    private const val MAX_NAME = 100
    private const val MAX_DEADLINE_DAYS = 365

    fun check(
        flow: ApprovalFlow,
        problems: MutableList<String>,
    ) {
        val name = flow.name
        if (name.isEmpty() || name.length > MAX_NAME || !name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
            problems += "flow name \"$name\" must be 1 to $MAX_NAME lower-case letters, digits and hyphens"
        }
        if (flow.version < 1) problems += "flow \"$name\" needs a version of 1 or more"
        if (flow.steps.isEmpty() || flow.steps.size > FlowRegistry.MAX_STEPS) {
            problems += "flow \"$name\" needs one to ${FlowRegistry.MAX_STEPS} steps"
            return
        }
        flow.steps.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            problems += "flow \"$name\" has two steps named \"$it\""
        }
        flow.steps.forEach { checkStep(name, it, problems) }
    }

    private fun checkStep(
        flowName: String,
        step: ApprovalStepDefinition,
        problems: MutableList<String>,
    ) {
        val where = "step \"${step.name}\" of flow \"$flowName\""
        if (step.name.isBlank() || step.name.length > MAX_NAME) {
            problems += "a step of flow \"$flowName\" needs a name of 1 to $MAX_NAME characters"
        }
        if (step.approvers.roles.isEmpty() && step.approvers.namedUserSettings.isEmpty()) problems += "$where has no approvers"
        checkTiming(where, step, problems)
        val escalation = step.escalation
        if (escalation != null && escalation.roles.isEmpty() && escalation.namedUserSettings.isEmpty()) {
            problems += "$where has an escalation with nobody in it"
        }
    }

    private fun checkTiming(
        where: String,
        step: ApprovalStepDefinition,
        problems: MutableList<String>,
    ) {
        if ((step.remindBefore != null || step.remindEvery != null || step.escalation != null) && step.deadlineWorkingDays == null) {
            problems += "$where has a reminder or an escalation but no deadline"
        }
        if (step.remindEvery != null && step.remindBefore == null) problems += "$where has remindEvery but no remindBefore"
        if (step.deadlineWorkingDays != null && step.deadlineWorkingDays !in 1..MAX_DEADLINE_DAYS) {
            problems += "$where has a deadline outside 1 to $MAX_DEADLINE_DAYS working days"
        }
        if (step.calendar !in BuiltInCalendars.NAMES) {
            problems +=
                "$where names the calendar \"${step.calendar}\", which is not one of ${BuiltInCalendars.NAMES.joinToString(", ")}"
        }
    }
}

/** Tells whether a date is a working day of a calendar (hub `spec/jobs.md` section 6). */
public fun interface WorkingDays {
    public fun isWorkingDay(
        calendar: String,
        date: LocalDate,
    ): Boolean
}

/** The deadline of a step (PRD W1): the end of the n-th working day after the day it started, in the tenant's time zone. */
public object Deadlines {
    // The last microsecond of the day: the databases keep instants to the microsecond, and a rounded-up nanosecond
    // would land on the next day.
    private val END_OF_DAY = LocalTime.of(23, 59, 59, 999_999_000)

    /** The instant the deadline ends, or null when the step has none. */
    public fun dueAt(
        started: Instant,
        workingDays: Int?,
        calendar: String,
        zone: ZoneId,
        days: WorkingDays,
    ): Instant? {
        if (workingDays == null) return null
        var local = started.atZone(zone).toLocalDate()
        var counted = 0
        while (counted < workingDays) {
            local = local.plusDays(1)
            if (days.isWorkingDay(calendar, local)) counted++
        }
        return local.atTime(END_OF_DAY).atZone(zone).toInstant()
    }

    /** The time zone of a tenant's setting; UTC when it is empty or unknown. */
    public fun zone(name: String?): ZoneId {
        if (name.isNullOrBlank()) return ZoneOffset.UTC
        return try {
            ZoneId.of(name.trim())
        } catch (_: DateTimeException) {
            ZoneOffset.UTC
        }
    }
}
