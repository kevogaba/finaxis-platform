package com.finaxis.platform.notifications.application.dispatch

import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.notifications.domain.NotificationChannel
import java.util.UUID

/** Where a dispatch stands. */
enum class DispatchStatus {
    /** Waiting, or retrying. */
    PENDING,

    /** The gateway accepted it. */
    SENT,

    /** Retries have ended; a person must look. */
    FAILED,

    /** There is nowhere to send it. */
    SKIPPED,
    ;

    /** Nothing writes a dispatch in this state again. */
    val isFinal: Boolean get() = this == SENT || this == SKIPPED
}

/** A dispatch to insert. */
data class NewDispatch(
    val organisationId: UUID,
    val eventCode: String,
    val channel: NotificationChannel,
    val recipientKind: RecipientKind,
    val recipientId: UUID,
    val subjectId: UUID?,
    val dedupeKey: String,
)

/** A stored dispatch. */
data class NotificationDispatch(
    val eventCode: String,
    val channel: NotificationChannel,
    val recipientKind: RecipientKind,
    val recipientId: UUID,
    val status: DispatchStatus,
    val subjectId: UUID? = null,
    val dedupeKey: String = "",
)

/** What one attempt left behind. [failureCode] is a closed code, never a message. */
data class DispatchOutcome(
    val status: DispatchStatus,
    val providerReference: String? = null,
    val failureCode: String? = null,
)

/** `notification_dispatch`. Every statement names the tenant. */
interface NotificationDispatchStore {
    /** Inserts a `PENDING` dispatch, or returns null when its dedupe key is already taken. */
    fun insertIfAbsent(dispatch: NewDispatch): UUID?

    /** The dispatch, or null. */
    fun find(
        organisationId: UUID,
        dispatchId: UUID,
    ): NotificationDispatch?

    /**
     * Records the template about to be sent. It is written only here, so a retry that sends
     * nothing keeps what was sent.
     */
    fun sending(
        organisationId: UUID,
        dispatchId: UUID,
        templateId: UUID,
        language: String,
    )

    /** Records one attempt's [outcome] and counts it; a `SENT` or `SKIPPED` row is left alone. */
    fun record(
        organisationId: UUID,
        dispatchId: UUID,
        outcome: DispatchOutcome,
    )

    /** The name the society is addressed by, or null. */
    fun societyName(organisationId: UUID): String?
}
