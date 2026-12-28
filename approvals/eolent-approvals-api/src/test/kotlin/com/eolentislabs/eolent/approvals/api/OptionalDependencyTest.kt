package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.contracts.Approvals
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The dependency of an owning module on Approvals is optional (ADR 0023, PRD K3): the module takes the contract as an
 * `ObjectProvider`, works without the add-on and keeps its record in its own "submitted" state.
 */
class OptionalDependencyTest {
    /** What an owning module does (the pattern of docs/contract.md): ask for approval when the add-on is there. */
    class Owner(
        private val approvals: ObjectProvider<Approvals>,
    ) {
        fun submit(): String = if (approvals.ifAvailable == null) "submitted" else "waiting-for-approval"
    }

    @Configuration(proxyBeanMethods = false)
    open class OwnerOnly {
        @Bean
        open fun owner(approvals: ObjectProvider<Approvals>) = Owner(approvals)
    }

    @Test
    @Trait("requirement", "K3")
    fun `an owning module starts and works without the add-on installed`() {
        AnnotationConfigApplicationContext(OwnerOnly::class.java).use { context ->
            assertFalse(context.getBeanProvider(Approvals::class.java).iterator().hasNext())
            assertEquals("submitted", context.getBean(Owner::class.java).submit())
        }
    }

    @Test
    @Trait("requirement", "K3")
    fun `the module's contract is the bean it offers when it is installed`() {
        val approvalsBean =
            ApprovalsAutoConfiguration::class.java.getMethod(
                "eolentApprovals",
                com.eolentislabs.eolent.approvals.application.ApprovalService::class.java,
            )
        assertTrue(Approvals::class.java.isAssignableFrom(approvalsBean.returnType))
    }
}
