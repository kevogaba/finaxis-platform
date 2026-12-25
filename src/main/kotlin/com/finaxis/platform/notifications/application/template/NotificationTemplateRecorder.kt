package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.notifications.domain.NotificationAuditActions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records a template change in the transaction of the write: one audit row of codes and counts,
 * never text, and the changed columns with their old and new values in the change log. A platform
 * default is recorded under the platform organisation, with its own audit action.
 */
@Component
class NotificationTemplateRecorder(
    private val auditService: AuditService,
    private val changes: ConfigurationChangeRecorder,
) {
    /** A new override. */
    fun created(
        actorId: UUID,
        template: NotificationTemplate,
    ) {
        audit(actorId, template)
        change(
            actorId,
            template,
            listOfNotNull(
                template.subject?.let { ColumnChange.added(SUBJECT, it) },
                ColumnChange.added(BODY, template.body),
                ColumnChange.added(ACTIVE, template.active),
            ),
        )
    }

    /** An override rewritten. */
    fun changed(
        actorId: UUID,
        before: NotificationTemplate,
        after: NotificationTemplate,
    ) {
        audit(actorId, after)
        change(
            actorId,
            after,
            listOfNotNull(
                ColumnChange.diff(SUBJECT, before.subject, after.subject),
                ColumnChange.diff(BODY, before.body, after.body),
                ColumnChange.diff(ACTIVE, before.active, after.active),
            ),
        )
    }

    private fun audit(
        actorId: UUID,
        template: NotificationTemplate,
    ) {
        auditService.record(
            AuditCommand(
                actorType = "USER",
                actorId = actorId.toString(),
                tenantId = owner(template).toString(),
                action =
                    if (template.organisationId == null) {
                        NotificationAuditActions.DEFAULT_TEMPLATE_MANAGE
                    } else {
                        NotificationAuditActions.TEMPLATE_MANAGE
                    },
                resourceType = "NOTIFICATION_TEMPLATE",
                resourceId = template.id.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                metadata =
                    mapOf(
                        "eventCode" to template.eventCode,
                        "channel" to template.channel.name,
                        "language" to template.language,
                        "active" to template.active,
                        "rowVersion" to template.rowVersion,
                    ),
            ),
        )
    }

    private fun owner(template: NotificationTemplate): UUID =
        template.organisationId ?: PlatformOrganisation.ID

    private fun change(
        actorId: UUID,
        template: NotificationTemplate,
        columns: List<ColumnChange>,
    ) {
        changes.record(
            ConfigurationChange(
                organisationId = owner(template),
                actorId = actorId,
                module = "notifications",
                entityType = "NOTIFICATION_TEMPLATE",
                entityId = template.id,
                tableAffected = "notification_template",
                columns = columns,
            ),
        )
    }

    private companion object {
        const val SUBJECT = "subject"
        const val BODY = "body"
        const val ACTIVE = "active"
    }
}
