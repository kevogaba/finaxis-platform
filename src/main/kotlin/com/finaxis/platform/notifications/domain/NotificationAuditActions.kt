package com.finaxis.platform.notifications.domain

/** The audit actions of the notifications module. */
object NotificationAuditActions {
    /** A tenant's message template was created or changed. */
    const val TEMPLATE_MANAGE = "notification_template.manage"

    /** A platform default message template was changed. */
    const val DEFAULT_TEMPLATE_MANAGE = "notification_default_template.manage"
}
