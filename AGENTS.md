# AGENTS.md

Guidance for AI coding agents (and humans) working in this repository.

## What this repository is

The Kotlin and Spring implementation of the **Approvals** add-on module of Eolent (hub [ADR 0013](https://github.com/eolent/eolent/blob/main/docs/adr/0013-add-on-modules.md)), on PostgreSQL and MySQL. The specification lives in the hub, [eolent/eolent](https://github.com/eolent/eolent): the PRD `docs/prd/approvals.md`, the ERD `docs/erd/approvals.md`, the API conventions and the ADRs. When this code and the specification disagree, the specification wins, and the fix is a pull request in one of the two repositories, not a silent difference. The .NET implementation, [eolent-approvals-dotnet](https://github.com/eolent/eolent-approvals-dotnet), has the same manifest, operations, permissions and OpenAPI contract; `ContractTest` compares them, and `dotnet-ref.txt` names the .NET commit it compares with. [`docs/contract.md`](docs/contract.md) lists every check that keeps this code in line with the specification and says how input is validated: read it before changing anything.

The kernel is **not** here: this repository uses the released `com.eolentislabs.eolent` artifacts from Maven Central ([eolent-kotlin](https://github.com/eolent/eolent-kotlin)). The main code uses the kernel and `eolent-identity-contracts` (the principal directory, hub ADR 0009) and sends e-mail through the kernel's `MailSender`; the tests host the identity, audit, tenants, localization, mail, jobs and settings modules. Something the module needs from the kernel is a change in eolent-kotlin first, released, then taken here by raising `eolent-kernel` (or `eolent-parties`) in `gradle/libs.versions.toml`.

## Layout

```
settings.gradle.kts, build.gradle.kts, gradle.properties   the version of every artifact is gradle.properties' version
gradle/libs.versions.toml     every dependency version, only here (eolent-kernel: the kernel release this builds on)
build-logic/                  the shared Gradle plugins (explicit API, warnings as errors, ktlint, detekt, publication)
approvals/eolent-approvals-domain, -contracts, -application, -infrastructure, -api, eolent-approvals   the module's layers and its artifact
```

Layer rules (checked by `ArchitectureTest`): the domain and the contracts import no framework; the application layer imports no Spring, JPA, JDBC or web type (Jackson trees are allowed there on purpose: the kernel's audit change sets are computed from them); the infrastructure layer does not use the api layer; projects depend only inwards.

## The code so far

- `-domain`: the rows as plain classes (`ApprovalRequest`, `ApprovalStep`, `ApprovalAssignment`, `ApprovalDecision`, `ApprovalDelegation`) and `StepRules`, the rules of a step with no database (PRD D3, W3).
- `-contracts`: what another module uses: `Approvals` (submit, withdraw, cancel and read, which take the caller's `Outbox`, so they run in the caller's unit of work), flows and steps as data classes (`ApprovalFlow`, `ApprovalStepDefinition`, `StepApprovers`), `DecisionPolicy`, the event names and their data.
- `-application`: `ApprovalService` (every use case), `FlowRegistry` (checks the flows at start-up, snapshots them as JSON), `Deadlines`, `ApprovalNotifier` and `ApproverResolver`, and the `ApprovalStore` port the infrastructure layer implements. The tests run the use cases over an in-memory store (`Harness`) that returns copies, rolls back a failed unit of work and checks the request's version like the real one must.
- `-infrastructure`: the five tables per vendor (`db/eolent-modules/approvals/{postgresql,mysql}`, history of their own, `ModuleSchema("approvals")` is a bean of the api layer), the JPA rows and `JpaApprovalStore` (`ApprovalsStores.approvals`). A request's `@Version` column is what makes two deciders racing meet a `ConcurrencyConflictException` (X2); the pending request per subject and flow is a unique `pending_marker` (S2). `ApprovalsDataContractTest` and `ApprovalServiceOnStoreTest` run on every database of the matrix (`-Peolent.db=postgres:18` or `mysql:9.7`).
- `-api`: `ApprovalsController` (the ten operations of the manifest), `ApprovalsAutoConfiguration` (`ModuleSchema`, stores, `FlowRegistry` from the `ApprovalFlow` beans, `ApprovalService` as the `Approvals` contract, `DecisionPolicy` beans, optional `AuditTrail`, `eolent.approvals.*` limits) and the job `Approvals.Reminders.Run`: it is `perTenant`, so the scheduler binds each active tenant and the job only calls `runDue()` (outside a tenant it fails). What the caller holds is read from the access check in the controller, never from the request: `Approvals.Requests.Read` is "read every request", `Approvals.Delegations.Manage` is `mayManageOthers`. A refused agent decision is also a denied audit entry (`SecurityAudit.denied`). `ContractTest` compares the manifest and the served OpenAPI description with the .NET golden files (`src/test/resources/dotnet`); `ApprovalsApiTest` runs on every database of the matrix.
- A step's refusals that the PRD gives as `403` (own request, agent) are declared and answered `422` for now: the kernel of alpha.17 allows a module code only with 400, 409 or 422. Kernel PR eolent-kotlin#253 and hub PR eolent/eolent#248 allow 403; after a kernel release that has it, bump `eolent-kernel` in `gradle/libs.versions.toml`, move the two codes in `module.json` and the service's refusals back to 403 (a test, `the refusals the PRD gives as 403 are declared 422 ...`, fails then as the reminder) and update this note.

## Versions

- One version for every artifact (`version` in `gradle.properties`), and the `version` of the module manifest equals it (`checkManifestVersions`).
- While the major version is `0`, a version of Approvals supports one kernel minor: `0.2.x` needs a `0.2` kernel.
- **Releases are the maintainers' decision.** Do not create tags, run the release workflow or publish anything.

## Rules

1. Warnings are errors. Do not suppress an analyzer to make the build pass; fix the code.
2. A new dependency must be permissive (hub ADR 0005); add its version to `gradle/libs.versions.toml` only; `./gradlew checkLicense` checks it.
3. Sign off every commit (`git commit -s`); the DCO check rejects unsigned commits.
4. Never commit secrets, credentials, tokens or personal data. Sample data uses invented names and the domains `example.com`, `*.example` and `*.test`.
5. Keep pull requests small and tied to one plan item.
6. Every test of a PRD requirement says so with `@Trait("requirement", "I3")`; CI fails on a requirement id the PRD does not have, and on a requirement without a test once the module is complete (`docs/contract.md`, check 2).
7. This repository is public. A file, test or commit message names no customer, employer, internal project or private repository, and holds no path of a machine.
8. Before you build a new feature, check the hub's [list of planned commercial add-ons](https://github.com/eolent/eolent/blob/main/docs/free-and-commercial.md#planned-commercial-add-ons). A feature on it is not added to the open-source repositories; tell the person you work for instead (hub [ADR 0028](https://github.com/eolent/eolent/blob/main/docs/adr/0028-commercial-features-and-contributions.md)).

## Checks before proposing a change

```bash
./gradlew build                          # tests run on PostgreSQL 18 (Docker)
./gradlew test -Peolent.db=mysql:9.7     # the same tests on MySQL
./gradlew checkLicense
```
