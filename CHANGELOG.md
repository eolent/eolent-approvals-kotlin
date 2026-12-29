# Changelog

All notable changes to this repository. The format follows [Keep a Changelog](https://keepachangelog.com); versions follow the Eolent version line (hub ADR 0024).

## [Unreleased]

- **Changed (breaking):** the HTTP status of three refusals goes from `422` to `403`: `Approvals.Requests.OwnRequest`, `Approvals.AgentsCannotDecide` and any refusal of a `DecisionPolicy` (the extension point of approvals-compliance). A client or policy that matches on 422 for them must match on 403.
- Version `0.2.0-alpha.19` on the shared line, on kernel `0.2.0-alpha.19`. The two refusals the PRD gives as 403 (`Approvals.Requests.OwnRequest`, `Approvals.AgentsCannotDecide`) and a decision policy's refusal answer `403` again, as in eolent-dotnet; the manifest is the .NET one but for its version.

- The repository: Gradle build, the five layer projects and the artifact `eolent-approvals`, CI (build, tests on PostgreSQL 18 and MySQL 9.7, licences), DCO, nightly and release workflows, as in the other Kotlin add-ons. No module code yet.
- The domain, contracts and application layers: flows and their checks, submit, decide (any and all, four-eyes, agents never decide, delegation, decision policy), withdraw, cancel, deadlines in working days, reminders and escalation, and the e-mails through the kernel's `MailSender`.
- The infrastructure layer: the tables on PostgreSQL and MySQL, the JPA store, and the data contract on both databases.
- The api layer: the ten operations of the manifest (the .NET module's HTTP contract, compared with its golden OpenAPI description), the auto-configuration, the reminder job `Approvals.Reminders.Run` (per tenant), a denied audit entry for a refused agent decision, and every PRD requirement has a test (CI now fails when one has none).
