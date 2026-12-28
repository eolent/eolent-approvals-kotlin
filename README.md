# eolent-approvals-kotlin

The **Approvals** add-on module of [Eolent](https://github.com/eolent/eolent) for Kotlin and Spring Boot, on PostgreSQL and MySQL: approval flows of one to ten steps, deadlines, delegation and e-mail to approvers.

It is the Kotlin implementation of the specification in the hub (PRD `docs/prd/approvals.md`, ERD `docs/erd/approvals.md`, [ADR 0013](https://github.com/eolent/eolent/blob/main/docs/adr/0013-add-on-modules.md)); the C# implementation is [eolent-approvals-dotnet](https://github.com/eolent/eolent-approvals-dotnet) and the screens are [eolent-approvals-react](https://github.com/eolent/eolent-approvals-react), shared by both.

It builds on the released artifacts of [eolent-kotlin](https://github.com/eolent/eolent-kotlin) (Maven Central, group `com.eolentislabs.eolent`): the kernel, the identity contracts (the principal directory), the mail module for the e-mail to approvers, the jobs module for deadlines and reminders, and the settings module.

## Status

Alpha, in development. The repository has its build, CI and layer projects; the module itself is added in small pull requests (plan K2 of `KOTLIN-ADDONS-PLAN.md` in the strategy repository). Nothing is released or published yet.

## Build

JDK 25 and Docker (the data tests start PostgreSQL and MySQL with Testcontainers).

```bash
./gradlew build                     # compile (warnings are errors), ktlint, detekt, tests on PostgreSQL 18
./gradlew test -Peolent.db=mysql:9.7
```

Licence: Apache-2.0.
