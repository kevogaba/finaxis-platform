package com.finaxis.platform.notifications.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.NotificationTemplateRecord
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_TEMPLATE
import com.finaxis.platform.notifications.application.template.NotificationTemplate
import com.finaxis.platform.notifications.application.template.NotificationTemplateStore
import com.finaxis.platform.notifications.application.template.TemplateContent
import com.finaxis.platform.notifications.application.template.TemplateFilter
import com.finaxis.platform.notifications.application.template.TemplateKey
import com.finaxis.platform.notifications.application.template.TemplatePage
import com.finaxis.platform.notifications.domain.NotificationChannel
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `notification_template` (`V80`): a tenant's rows by tenant, the platform's apart. */
@Component
class JooqNotificationTemplateStore(
    private val dsl: DSLContext,
) : NotificationTemplateStore {
    override fun search(
        organisationId: UUID,
        filter: TemplateFilter,
    ): TemplatePage = page(visibleTo(organisationId), filter)

    override fun searchDefaults(filter: TemplateFilter): TemplatePage =
        page(NOTIFICATION_TEMPLATE.ORGANISATION_ID.isNull, filter)

    override fun lockDefault(
        eventCode: String,
        channel: NotificationChannel,
        language: String,
    ): NotificationTemplate? =
        dsl
            .selectFrom(NOTIFICATION_TEMPLATE)
            .where(NOTIFICATION_TEMPLATE.ORGANISATION_ID.isNull)
            .and(NOTIFICATION_TEMPLATE.EVENT_CODE.eq(eventCode))
            .and(NOTIFICATION_TEMPLATE.CHANNEL.eq(channel.name))
            .and(NOTIFICATION_TEMPLATE.LANGUAGE.eq(language))
            .forUpdate()
            .fetchOne()
            ?.let(::toTemplate)

    override fun updateDefault(
        id: UUID,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate =
        rewrite(NOTIFICATION_TEMPLATE.ORGANISATION_ID.isNull, id, content, actorId)

    private fun page(
        scope: Condition,
        filter: TemplateFilter,
    ): TemplatePage {
        val condition =
            DSL.and(
                listOfNotNull(
                    scope,
                    filter.eventCode?.let { NOTIFICATION_TEMPLATE.EVENT_CODE.eq(it) },
                    filter.channel?.let { NOTIFICATION_TEMPLATE.CHANNEL.eq(it.name) },
                    filter.language?.let { NOTIFICATION_TEMPLATE.LANGUAGE.eq(it) },
                ),
            )
        val rows =
            dsl
                .selectFrom(NOTIFICATION_TEMPLATE)
                .where(condition)
                .orderBy(
                    NOTIFICATION_TEMPLATE.ORGANISATION_ID.asc().nullsLast(),
                    NOTIFICATION_TEMPLATE.EVENT_CODE,
                    NOTIFICATION_TEMPLATE.CHANNEL,
                    NOTIFICATION_TEMPLATE.LANGUAGE,
                ).limit(filter.size)
                .offset(filter.page.toLong() * filter.size)
                .fetch()
        return TemplatePage(
            items = rows.map(::toTemplate),
            totalItems = dsl.fetchCount(NOTIFICATION_TEMPLATE, condition).toLong(),
        )
    }

    override fun active(
        organisationId: UUID,
        eventCode: String,
        channel: NotificationChannel,
    ): List<NotificationTemplate> =
        dsl
            .selectFrom(NOTIFICATION_TEMPLATE)
            .where(visibleTo(organisationId))
            .and(NOTIFICATION_TEMPLATE.EVENT_CODE.eq(eventCode))
            .and(NOTIFICATION_TEMPLATE.CHANNEL.eq(channel.name))
            .and(NOTIFICATION_TEMPLATE.ACTIVE.isTrue)
            .fetch()
            .map(::toTemplate)

    override fun insertIfAbsent(
        key: TemplateKey,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate? {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(NOTIFICATION_TEMPLATE)
            .set(NOTIFICATION_TEMPLATE.ORGANISATION_ID, key.organisationId)
            .set(NOTIFICATION_TEMPLATE.EVENT_CODE, key.eventCode)
            .set(NOTIFICATION_TEMPLATE.CHANNEL, key.channel.name)
            .set(NOTIFICATION_TEMPLATE.LANGUAGE, key.language)
            .set(NOTIFICATION_TEMPLATE.SUBJECT, content.subject)
            .set(NOTIFICATION_TEMPLATE.BODY, content.body)
            .set(NOTIFICATION_TEMPLATE.ACTIVE, content.active)
            .set(NOTIFICATION_TEMPLATE.CREATED_AT, now)
            .set(NOTIFICATION_TEMPLATE.CREATED_BY, actorId)
            .set(NOTIFICATION_TEMPLATE.UPDATED_AT, now)
            .set(NOTIFICATION_TEMPLATE.UPDATED_BY, actorId)
            .onConflictDoNothing()
            .returning()
            .fetchOne()
            ?.let(::toTemplate)
    }

    override fun lock(key: TemplateKey): NotificationTemplate? =
        dsl
            .selectFrom(NOTIFICATION_TEMPLATE)
            .where(NOTIFICATION_TEMPLATE.ORGANISATION_ID.eq(key.organisationId))
            .and(NOTIFICATION_TEMPLATE.EVENT_CODE.eq(key.eventCode))
            .and(NOTIFICATION_TEMPLATE.CHANNEL.eq(key.channel.name))
            .and(NOTIFICATION_TEMPLATE.LANGUAGE.eq(key.language))
            .forUpdate()
            .fetchOne()
            ?.let(::toTemplate)

    override fun update(
        organisationId: UUID,
        id: UUID,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate =
        rewrite(NOTIFICATION_TEMPLATE.ORGANISATION_ID.eq(organisationId), id, content, actorId)

    private fun rewrite(
        scope: Condition,
        id: UUID,
        content: TemplateContent,
        actorId: UUID,
    ): NotificationTemplate =
        toTemplate(
            checkNotNull(
                dsl
                    .update(NOTIFICATION_TEMPLATE)
                    .set(NOTIFICATION_TEMPLATE.SUBJECT, content.subject)
                    .set(NOTIFICATION_TEMPLATE.BODY, content.body)
                    .set(NOTIFICATION_TEMPLATE.ACTIVE, content.active)
                    .set(NOTIFICATION_TEMPLATE.UPDATED_AT, DSL.currentOffsetDateTime())
                    .set(NOTIFICATION_TEMPLATE.UPDATED_BY, actorId)
                    .set(
                        NOTIFICATION_TEMPLATE.ROW_VERSION,
                        NOTIFICATION_TEMPLATE.ROW_VERSION.plus(1),
                    ).where(scope)
                    .and(NOTIFICATION_TEMPLATE.ID.eq(id))
                    .returning()
                    .fetchOne(),
            ),
        )

    private fun visibleTo(organisationId: UUID): Condition =
        NOTIFICATION_TEMPLATE.ORGANISATION_ID
            .isNull
            .or(NOTIFICATION_TEMPLATE.ORGANISATION_ID.eq(organisationId))

    private fun toTemplate(row: NotificationTemplateRecord) =
        NotificationTemplate(
            id = checkNotNull(row.id),
            organisationId = row.organisationId,
            eventCode = checkNotNull(row.eventCode),
            channel = NotificationChannel.valueOf(checkNotNull(row.channel)),
            language = checkNotNull(row.language),
            subject = row.subject,
            body = checkNotNull(row.body),
            active = checkNotNull(row.active),
            rowVersion = checkNotNull(row.rowVersion),
            updatedAt = checkNotNull(row.updatedAt).toInstant(),
        )
}
