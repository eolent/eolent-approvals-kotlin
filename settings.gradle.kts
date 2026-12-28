pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        // The nightly build against the kernel's main: the kernel built from a checkout, published to a folder
        // (-Peolent.repository=<folder>); only a project that names the folder looks there.
        providers.gradleProperty("eolent.repository").orNull?.let { maven { url = uri(it) } }
    }
}

rootProject.name = "eolent-approvals-kotlin"

include(":approvals:eolent-approvals-domain")
include(":approvals:eolent-approvals-contracts")
include(":approvals:eolent-approvals-application")
include(":approvals:eolent-approvals-infrastructure")
include(":approvals:eolent-approvals-api")
include(":approvals:eolent-approvals")
