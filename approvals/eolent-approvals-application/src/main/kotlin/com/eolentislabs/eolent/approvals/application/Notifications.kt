package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.approvals.domain.ApprovalRequest
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.LocalizationContext
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.mail.MailLimits
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.UUID

/** The kinds of e-mail the module sends (PRD N1). */
public enum class MailKind(
    internal val keyName: String,
    internal val messageName: String,
) {
    /** A step became current: the assignees are asked to decide. */
    STEP_STARTED("stepstarted", "StepStarted"),

    /** A step is near or past its deadline: the assignees who have not decided are reminded. */
    REMINDER("reminder", "Reminder"),

    /** The fallback of a step was added. */
    ESCALATED("escalated", "Escalated"),

    /** The requester is told the outcome. */
    APPROVED("approved", "Approved"),

    /** The requester is told the outcome, with the comment. */
    REJECTED("rejected", "Rejected"),

    /** The requester is told that the request was withdrawn. */
    WITHDRAWN("withdrawn", "Withdrawn"),

    /** The requester is told that the owning module cancelled the request. */
    CANCELLED("cancelled", "Cancelled"),
}

/**
 * Queues the module's e-mails through the kernel's mail sender, in the unit of work of the change that causes them (hub
 * ADR 0027): a rolled-back change sends nothing, and the key
 * `approvals:<kind>:<request>:<step>:<n>:<hash of request and person>` makes a repeat send once. The text is the module's
 * localized message in the tenant's default culture (a person has no language of their own yet); it holds the request's
 * title and link, never the record or its data. Without the mail module the sender refuses quietly and nothing is sent.
 */
public class ApprovalNotifier(
    private val mail: MailSender,
    private val directory: PrincipalDirectory,
    private val localizer: MessageLocalizer,
    private val cultures: DefaultCultures,
    private val settings: Settings,
) {
    /** One message of [kind] for each of [recipients]; [number] tells repeats apart (the reminder number). */
    @Suppress("LongParameterList") // What a message of the PRD needs: kind, request, step, repeat, people, comment, deadline.
    public fun send(
        kind: MailKind,
        request: ApprovalRequest,
        stepName: String?,
        stepIndex: Int,
        number: Int,
        recipients: Collection<UUID>,
        comment: String?,
        dueAt: Instant?,
    ) {
        if (recipients.isEmpty()) return
        val mailText = compose(kind, request, stepName, comment, dueAt) ?: return
        for (chunk in recipients.chunked(PrincipalDirectory.MAX_ITEMS)) {
            for (contact in directory.contacts(chunk)) {
                // A person with no address still decides in the application; nobody is mailed a made-up one.
                val address = contact.email?.takeIf { it.isNotEmpty() } ?: continue
                val key = "approvals:${kind.keyName}:${compact(request.id)}:$stepIndex:$number:${recipient(request.id, contact.id)}"
                mail.queue(MailMessage(key, listOf(address), mailText.subject, mailText.text, mailText.html))
            }
        }
    }

    private class Composed(
        val subject: String,
        val text: String,
        val html: String,
    )

    // The message in the tenant's default culture, or null when the module has no text for it.
    private fun compose(
        kind: MailKind,
        request: ApprovalRequest,
        stepName: String?,
        comment: String?,
        dueAt: Instant?,
    ): Composed? {
        val tenantId = TenantContext.requireTenantId()
        val context = LocalizationContext(null, cultures.tenantDefault(tenantId), cultures.deploymentDefault())
        val link = absoluteLink(request.link, tenantId)
        val arguments =
            mapOf(
                "title" to request.title,
                "flow" to request.flow,
                "step" to (stepName ?: ""),
                "link" to (link ?: ""),
                "comment" to (comment ?: ""),
                "dueAt" to (dueAt?.let { DUE_FORMAT.format(it.atOffset(ZoneOffset.UTC)) } ?: ""),
            )
        val subject = localizer.localize("Approvals.Mail.${kind.messageName}.Subject", context, arguments)?.text ?: return null
        val body = localizer.localize("Approvals.Mail.${kind.messageName}.Body", context, arguments)?.text ?: return null
        val text = if (link == null || body.contains(link)) body else "$body\n\n$link"
        val html = "<p>" + escape(text).replace("\n\n", "</p><p>").replace("\n", "<br>") + "</p>"
        return Composed(subjectLine(subject), text, html)
    }

    // The recipient's part of a mail key: a one-way hash of the request and the person, so the key holds no identifier of a
    // person (hub ADR 0027) and still differs per recipient.
    private fun recipient(
        requestId: UUID,
        principalId: UUID,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("${compact(requestId)}:${compact(principalId)}".toByteArray())
        return HexFormat.of().formatHex(digest, 0, HASH_BYTES)
    }

    private fun compact(id: UUID): String = id.toString().replace("-", "")

    private fun absoluteLink(
        link: String?,
        tenantId: UUID,
    ): String? {
        if (link.isNullOrBlank()) return null
        val absolute = parse(link)
        if (absolute?.isAbsolute == true) return if (absolute.scheme == "http" || absolute.scheme == "https") link else null
        val base = settings.string(ApprovalsSettings.BASE_URL, SettingContext(tenantId)).trim().trimEnd('/')
        return if (base.isEmpty()) null else base + "/" + link.trimStart('/')
    }

    private fun parse(text: String): URI? =
        try {
            URI(text)
        } catch (_: URISyntaxException) {
            null
        }

    // A subject line has no line break and fits the mail sender's limit.
    private fun subjectLine(subject: String): String = subject.replace(LINE_BREAKS, " ").take(MailLimits.MAX_SUBJECT_LENGTH)

    private fun escape(text: String): String =
        text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    private companion object {
        const val HASH_BYTES = 12
        val DUE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
        val LINE_BREAKS = Regex("\\R")
    }
}

/** Finds the people who decide a step: the holders of its roles and the users that its settings list (PRD S4). */
public class ApproverResolver(
    private val directory: PrincipalDirectory,
    private val settings: Settings,
) {
    /** The distinct active people for [roles] and [namedUserSettings], in a stable order. */
    public fun resolve(
        roles: List<String>,
        namedUserSettings: List<String>,
    ): List<UUID> {
        val ids = HashSet<UUID>()
        roles.forEach { ids += directory.roleHolderIds(it) }
        val context = SettingContext(TenantContext.requireTenantId())
        val named = HashSet<UUID>()
        for (name in namedUserSettings) {
            for (part in settings.string(name, context).split(',')) {
                runCatching { UUID.fromString(part.trim()) }.getOrNull()?.let { named += it }
            }
        }
        // A named user may be disabled or gone: only active users decide.
        for (chunk in named.chunked(PrincipalDirectory.MAX_ITEMS)) {
            directory.contacts(chunk).forEach { ids += it.id }
        }
        return ids.sortedBy { it.toString() }
    }
}
