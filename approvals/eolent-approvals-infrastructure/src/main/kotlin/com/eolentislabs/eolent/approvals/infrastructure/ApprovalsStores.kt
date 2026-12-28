package com.eolentislabs.eolent.approvals.infrastructure

import com.eolentislabs.eolent.approvals.application.ApprovalStore
import jakarta.persistence.EntityManager

/**
 * The store of the module on JPA, built over the application's [EntityManager]. Every statement is confined to the current
 * tenant.
 */
public class ApprovalsStores(
    em: EntityManager,
) {
    public val approvals: ApprovalStore = JpaApprovalStore(em)
}
