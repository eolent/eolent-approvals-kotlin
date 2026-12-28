plugins { id("eolent.kotlin-library") }

description = "Eolent Approvals module, contracts: what other modules use (submit, withdraw, cancel, read, flows, events)."

dependencies {
    // The kernel carries the outbox the contract takes and JSON for a request's data (hub ADR 0009: no other module's classes).
    api(libs.eolent.kernel)
}
