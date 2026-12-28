plugins { id("eolent.kotlin-library") }

description = "Eolent Approvals module, application layer: the use cases and the store ports."

dependencies {
    api(project(":approvals:eolent-approvals-domain"))
    api(project(":approvals:eolent-approvals-contracts"))
    api(libs.eolent.kernel)
    // The principal directory (who holds a role, how to reach a person) is used only through the identity contracts (hub ADR 0009).
    api(libs.eolent.identity.contracts)
}
