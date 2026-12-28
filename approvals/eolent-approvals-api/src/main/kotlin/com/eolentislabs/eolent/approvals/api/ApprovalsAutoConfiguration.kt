package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.ApprovalNotifier
import com.eolentislabs.eolent.approvals.application.ApprovalService
import com.eolentislabs.eolent.approvals.application.ApprovalsOptions
import com.eolentislabs.eolent.approvals.application.ApproverResolver
import com.eolentislabs.eolent.approvals.application.FlowRegistry
import com.eolentislabs.eolent.approvals.application.WorkingDays
import com.eolentislabs.eolent.approvals.contracts.ApprovalFlow
import com.eolentislabs.eolent.approvals.contracts.Approvals
import com.eolentislabs.eolent.approvals.contracts.DecisionPolicy
import com.eolentislabs.eolent.approvals.infrastructure.ApprovalsStores
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.scheduler.WorkingDayCalendars
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurationPackages
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar
import org.springframework.core.type.AnnotationMetadata
import java.time.Clock

/** Settings of the Approvals module (`eolent.approvals.*`). */
@ConfigurationProperties("eolent.approvals")
public data class ApprovalsProperties(
    /** The most reminders one step sends. */
    val maxRemindersPerStep: Int = ApprovalsOptions().maxRemindersPerStep,
    /** The most steps one run of the reminder job handles. */
    val maxStepsPerRun: Int = ApprovalsOptions().maxStepsPerRun,
    /** The longest `data` of a submit, in bytes. */
    val maxDataBytes: Int = ApprovalsOptions().maxDataBytes,
)

/** Lets Hibernate find the module's rows next to the application's own entities. */
internal class ApprovalsEntityPackages : ImportBeanDefinitionRegistrar {
    override fun registerBeanDefinitions(
        importingClassMetadata: AnnotationMetadata,
        registry: BeanDefinitionRegistry,
    ) {
        AutoConfigurationPackages.register(registry, "com.eolentislabs.eolent.approvals.infrastructure")
    }
}

/**
 * The Approvals module: its tables (`db/eolent-modules/approvals`), the use cases, the contract other modules use
 * ([Approvals], the same service), the operations and the reminder job. An application registers its flows as
 * [ApprovalFlow] beans and its own rules as [DecisionPolicy] beans. Add it after Identity, Settings and Jobs.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class])
@EnableConfigurationProperties(ApprovalsProperties::class)
@Import(ApprovalsEntityPackages::class, ApprovalsController::class)
public class ApprovalsAutoConfiguration {
    @Bean
    public fun eolentApprovalsSchema(): ModuleSchema = ModuleSchema("approvals")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentApprovalsStores(em: EntityManager): ApprovalsStores = ApprovalsStores(em)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentApprovalsWorkingDays(calendars: WorkingDayCalendars): WorkingDays =
        WorkingDays { calendar, date -> calendars.isWorkingDay(calendar, date, TenantContext.currentTenantId) }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentApprovalFlows(flows: ObjectProvider<ApprovalFlow>): FlowRegistry = FlowRegistry(flows.orderedStream().toList())

    @Bean
    @ConditionalOnMissingBean
    public fun eolentApproverResolver(
        directory: PrincipalDirectory,
        settings: Settings,
    ): ApproverResolver = ApproverResolver(directory, settings)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentApprovalNotifier(
        mail: MailSender,
        directory: PrincipalDirectory,
        localizer: MessageLocalizer,
        cultures: DefaultCultures,
        settings: Settings,
    ): ApprovalNotifier = ApprovalNotifier(mail, directory, localizer, cultures, settings)

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList") // The collaborators of the service; each is a bean of the platform.
    public fun eolentApprovalService(
        stores: ApprovalsStores,
        flows: FlowRegistry,
        resolver: ApproverResolver,
        notifier: ApprovalNotifier,
        directory: PrincipalDirectory,
        settings: Settings,
        workingDays: WorkingDays,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        properties: ApprovalsProperties,
        policies: ObjectProvider<DecisionPolicy>,
        audit: ObjectProvider<AuditTrail>,
    ): ApprovalService =
        ApprovalService(
            stores.approvals,
            flows,
            resolver,
            notifier,
            directory,
            settings,
            workingDays,
            unit,
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            ApprovalsOptions(properties.maxRemindersPerStep, properties.maxStepsPerRun, properties.maxDataBytes),
            policies.orderedStream().toList(),
            audit.ifAvailable,
        )

    /** What other modules inject: the contract, answered by the same service. */
    @Bean
    @ConditionalOnMissingBean(Approvals::class)
    public fun eolentApprovals(service: ApprovalService): Approvals = service

    /**
     * The reminder job (`Approvals.Reminders.Run`, `perTenant`): the scheduler runs it once for each active tenant, with
     * the tenant bound, so the job itself needs no loop. Run outside a tenant it fails: the stores refuse a statement
     * with no tenant.
     */
    @Bean
    public fun eolentApprovalsRemindersJob(service: ApprovalService): JobRegistration =
        JobRegistration(
            "Approvals.Reminders.Run",
            EolentJob { context ->
                context.checkNotCancelled()
                service.runDue()
            },
        )
}
