package com.eolentislabs.eolent.approvals.application

private const val DEFAULT_MAX_DATA_BYTES = 16 * 1024

/** The limits of the module. */
public data class ApprovalsOptions(
    /** The most reminders one step sends (PRD W2). */
    val maxRemindersPerStep: Int = 10,
    /** The most steps one run of the reminder job handles. */
    val maxStepsPerRun: Int = 200,
    /** The longest `data` of a submit, in bytes (PRD S1). */
    val maxDataBytes: Int = DEFAULT_MAX_DATA_BYTES,
) {
    init {
        // With 0 a step's reminder time would never be cleared and the job would take it up on every run.
        require(maxRemindersPerStep >= 1) { "maxRemindersPerStep is at least 1" }
        require(maxStepsPerRun >= 1) { "maxStepsPerRun is at least 1" }
        require(maxDataBytes >= 1) { "maxDataBytes is at least 1" }
    }
}

/** The names of the module's settings (all of scope tenant). */
public object ApprovalsSettings {
    /** An IANA time zone name; deadlines end at midnight there. `UTC` by default. */
    public const val TIME_ZONE: String = "Approvals.TimeZone"

    /** Flow names, comma-separated, whose requesters may decide their own request (PRD D5). Empty by default. */
    public const val ALLOW_SELF_APPROVAL: String = "Approvals.AllowSelfApproval"

    /** The address of the application, put before a relative link of a subject in e-mails (`https://app.example.com`). */
    public const val BASE_URL: String = "Approvals.BaseUrl"
}

/** The codes of the errors of the module (declared in `module.json`). */
public object ApprovalErrors {
    /** The subject already has a pending request of the flow. */
    public const val ALREADY_PENDING: String = "Approvals.Requests.AlreadyPending"

    /** A step has nobody to decide. */
    public const val NO_APPROVER: String = "Approvals.Requests.NoApprover"

    /** The step is not the current one any more. */
    public const val STEP_CHANGED: String = "Approvals.Requests.StepChanged"

    /** The person decided this step already. */
    public const val ALREADY_DECIDED: String = "Approvals.Requests.AlreadyDecided"

    /** The requester may not decide their own request. */
    public const val OWN_REQUEST: String = "Approvals.Requests.OwnRequest"

    /** An agent never decides. */
    public const val AGENTS_CANNOT_DECIDE: String = "Approvals.AgentsCannotDecide"

    /** The request is final. */
    public const val NOT_PENDING: String = "Approvals.Requests.NotPending"

    /** No flow of that name is registered. */
    public const val UNKNOWN_FLOW: String = "Approvals.Flows.Unknown"

    /** A delegation is not allowed. */
    public const val INVALID_DELEGATION: String = "Approvals.Delegations.Invalid"
}
