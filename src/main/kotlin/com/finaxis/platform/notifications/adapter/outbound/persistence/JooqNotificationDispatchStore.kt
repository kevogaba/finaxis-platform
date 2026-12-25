package com.finaxis.platform.notifications.adapter.outbound.persistence

import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.notifications.application.dispatch.DispatchOutcome
import com.finaxis.platform.notifications.application.dispatch.DispatchStatus
import com.finaxis.platform.notifications.application.dispatch.NewDispatch
import com.finaxis.platform.notifications.application.dispatch.NotificationDispatch
import com.finaxis.platform.notifications.application.dispatch.NotificationDispatchStore
import com.finaxis.platform.notifications.domain.NotificationChannel
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The column's bound. */
private const val MAX_REFERENCE = 200

/** A dispatch in one of these is never written again. */
private val FINAL_STATUSES = DispatchStatus.entries.filter { it.isFinal }.map { it.name }

/** `notification_dispatch` (`V80`); every statement names the tenant. */
@Component
class JooqNotificationDispatchStore(
    private val dsl: DSLContext,
) : NotificationDispatchStore {
    override fun insertIfAbsent(dispatch: NewDispatch): UUID? {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(NOTIFICATION_DISPATCH)
            .set(NOTIFICATION_DISPATCH.ORGANISATION_ID, dispatch.organisationId)
            .set(NOTIFICATION_DISPATCH.RECIPIENT_KIND, dispatch.recipientKind.name)
            .set(NOTIFICATION_DISPATCH.RECIPIENT_ID, dispatch.recipientId)
            .set(NOTIFICATION_DISPATCH.SUBJECT_ID, dispatch.subjectId)
            .set(NOTIFICATION_DISPATCH.EVENT_CODE, dispatch.eventCode)
            .set(NOTIFICATION_DISPATCH.CHANNEL, dispatch.channel.name)
            .set(NOTIFICATION_DISPATCH.DEDUPE_KEY, dispatch.dedupeKey)
            .set(NOTIFICATION_DISPATCH.STATUS, DispatchStatus.PENDING.name)
            .set(NOTIFICATION_DISPATCH.CREATED_AT, now)
            .set(NOTIFICATION_DISPATCH.UPDATED_AT, now)
            .onConflictDoNothing()
            .returning(NOTIFICATION_DISPATCH.ID)
            .fetchOne()
            ?.id
    }

    override fun find(
        organisationId: UUID,
        dispatchId: UUID,
    ): NotificationDispatch? =
        dsl
            .selectFrom(NOTIFICATION_DISPATCH)
            .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(organisationId))
            .and(NOTIFICATION_DISPATCH.ID.eq(dispatchId))
            .fetchOne()
            ?.let {
                NotificationDispatch(
                    eventCode = checkNotNull(it.eventCode),
                    channel = NotificationChannel.valueOf(checkNotNull(it.channel)),
                    recipientKind = RecipientKind.valueOf(checkNotNull(it.recipientKind)),
                    recipientId = checkNotNull(it.recipientId),
                    status = DispatchStatus.valueOf(checkNotNull(it.status)),
                    subjectId = it.subjectId,
                    dedupeKey = checkNotNull(it.dedupeKey),
                )
            }

    override fun sending(
        organisationId: UUID,
        dispatchId: UUID,
        templateId: UUID,
        language: String,
    ) {
        dsl
            .update(NOTIFICATION_DISPATCH)
            .set(NOTIFICATION_DISPATCH.TEMPLATE_ID, templateId)
            .set(NOTIFICATION_DISPATCH.LANGUAGE, language)
            .set(NOTIFICATION_DISPATCH.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(NOTIFICATION_DISPATCH.ROW_VERSION, NOTIFICATION_DISPATCH.ROW_VERSION.plus(1))
            .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(organisationId))
            .and(NOTIFICATION_DISPATCH.ID.eq(dispatchId))
            .and(NOTIFICATION_DISPATCH.STATUS.notIn(FINAL_STATUSES))
            .execute()
    }

    override fun record(
        organisationId: UUID,
        dispatchId: UUID,
        outcome: DispatchOutcome,
    ) {
        dsl
            .update(NOTIFICATION_DISPATCH)
            .set(NOTIFICATION_DISPATCH.STATUS, outcome.status.name)
            .set(
                NOTIFICATION_DISPATCH.PROVIDER_REFERENCE,
                outcome.providerReference?.take(MAX_REFERENCE)?.ifBlank { null },
            ).set(NOTIFICATION_DISPATCH.FAILURE_CODE, outcome.failureCode)
            .set(NOTIFICATION_DISPATCH.ATTEMPTS, NOTIFICATION_DISPATCH.ATTEMPTS.plus(1))
            .set(NOTIFICATION_DISPATCH.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(NOTIFICATION_DISPATCH.ROW_VERSION, NOTIFICATION_DISPATCH.ROW_VERSION.plus(1))
            .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(organisationId))
            .and(NOTIFICATION_DISPATCH.ID.eq(dispatchId))
            .and(NOTIFICATION_DISPATCH.STATUS.notIn(FINAL_STATUSES))
            .execute()
    }

    override fun societyName(organisationId: UUID): String? =
        dsl
            .select(ORGANISATION.DISPLAY_NAME)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.DISPLAY_NAME)
}
