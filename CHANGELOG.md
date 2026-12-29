# Changelog

All notable changes to this repository. The format follows [Keep a Changelog](https://keepachangelog.com); versions follow the Eolent version line (hub ADR 0024).

## [Unreleased]

## 0.2.0-alpha.20

On the shared version line with eolent-kotlin, eolent-dotnet and eolent-react `0.2.0-alpha.20` (hub ADR 0024). Built on the released kernel `0.2.0-alpha.20`. The module is unchanged: no change in its code or API beyond the version.

- Kernel `0.2.0-alpha.20`.
- The copies of the .NET module's manifest and OpenAPI description (`dotnet-ref.txt`) are at the eolent-approvals-dotnet `0.2.0-alpha.20` release commit.

**Upgrade from `0.2.0-alpha.19`:** change the version of `eolent-approvals` to `0.2.0-alpha.20` (the one version for all of Eolent, hub ADR 0024); it needs the `0.2.0-alpha.20` kernel.

## 0.2.0-alpha.19

First release of this repository, on the shared version line.

- Version `0.2.0-alpha.19` on the shared line, on kernel `0.2.0-alpha.19`. The two refusals the PRD gives as 403 (`Approvals.Requests.OwnRequest`, `Approvals.AgentsCannotDecide`) and a decision policy's refusal answer `403` again, as in eolent-dotnet; the manifest is the .NET one but for its version.

- The repository: Gradle build, the five layer projects and the artifact `eolent-approvals`, CI (build, tests on PostgreSQL 18 and MySQL 9.7, licences), DCO, nightly and release workflows, as in the other Kotlin add-ons. No module code yet.
- The domain, contracts and application layers: flows and their checks, submit, decide (any and all, four-eyes, agents never decide, delegation, decision policy), withdraw, cancel, deadlines in working days, reminders and escalation, and the e-mails through the kernel's `MailSender`.
- The infrastructure layer: the tables on PostgreSQL and MySQL, the JPA store, and the data contract on both databases.
- The api layer: the ten operations of the manifest (the .NET module's HTTP contract, compared with its golden OpenAPI description), the auto-configuration, the reminder job `Approvals.Reminders.Run` (per tenant), a denied audit entry for a refused agent decision, and every PRD requirement has a test (CI now fails when one has none).
