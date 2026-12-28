plugins { id("eolent.kotlin-library") }

description =
    "Eolent Approvals module: approval flows of one to ten steps, deadlines, delegation and e-mail to approvers. The artifact an application installs."

dependencies { api(project(":approvals:eolent-approvals-api")) }
