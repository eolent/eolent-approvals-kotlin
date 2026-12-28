# Changelog

All notable changes to this repository. The format follows [Keep a Changelog](https://keepachangelog.com); versions follow the Eolent version line (hub ADR 0024).

## [Unreleased]

- The repository: Gradle build, the five layer projects and the artifact `eolent-approvals`, CI (build, tests on PostgreSQL 18 and MySQL 9.7, licences), DCO, nightly and release workflows, as in the other Kotlin add-ons. No module code yet.
- The domain, contracts and application layers: flows and their checks, submit, decide (any and all, four-eyes, agents never decide, delegation, decision policy), withdraw, cancel, deadlines in working days, reminders and escalation, and the e-mails through the kernel's `MailSender`.
- The infrastructure layer: the tables on PostgreSQL and MySQL, the JPA store, and the data contract on both databases.
