package com.finaxis.platform.payments.adapter.outbound.persistence

import com.fasterxml.jackson.annotation.JsonInclude
import com.finaxis.platform.jooq.tables.records.FileProfileRecord
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.profile.FileProfile
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.application.profile.NewFileProfile
import com.finaxis.platform.payments.application.profile.ProfileLock
import com.finaxis.platform.payments.domain.FileFormat
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileLayout
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.stereotype.Component
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** `file_profile` (`V113`); tenant-scoped throughout. */
@Component
@RegisterReflectionForBinding(FileLayout::class)
class JooqFileProfileStore(
    private val dsl: DSLContext,
) : FileProfileStore {
    override fun insert(
        organisationId: UUID,
        profile: NewFileProfile,
        actorId: UUID,
    ): FileProfile {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(FILE_PROFILE)
            .set(FILE_PROFILE.ORGANISATION_ID, organisationId)
            .set(FILE_PROFILE.CODE, profile.code)
            .set(FILE_PROFILE.NAME, profile.name)
            .set(FILE_PROFILE.KIND, profile.kind.name)
            .set(FILE_PROFILE.FORMAT, profile.format.name)
            .set(FILE_PROFILE.DEFINITION, encode(profile.layout))
            .set(FILE_PROFILE.STATUS, FileProfileStatus.ACTIVE.name)
            .set(FILE_PROFILE.CREATED_AT, now)
            .set(FILE_PROFILE.CREATED_BY, actorId)
            .set(FILE_PROFILE.UPDATED_AT, now)
            .set(FILE_PROFILE.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toProfile()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        lock: ProfileLock,
    ): FileProfile? {
        val query =
            dsl
                .selectFrom(FILE_PROFILE)
                .where(FILE_PROFILE.ORGANISATION_ID.eq(organisationId))
                .and(FILE_PROFILE.ID.eq(id))
        val row =
            when (lock) {
                ProfileLock.NONE -> query.fetchOne()
                ProfileLock.SHARE -> query.forShare().fetchOne()
                ProfileLock.UPDATE -> query.forUpdate().fetchOne()
            }
        return row?.toProfile()
    }

    override fun list(
        organisationId: UUID,
        kind: FileKind?,
        status: FileProfileStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<FileProfile> {
        var condition = FILE_PROFILE.ORGANISATION_ID.eq(organisationId)
        kind?.let { condition = condition.and(FILE_PROFILE.KIND.eq(it.name)) }
        status?.let { condition = condition.and(FILE_PROFILE.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(FILE_PROFILE)
                    .where(condition)
                    .orderBy(FILE_PROFILE.CODE)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toProfile() },
            totalItems = dsl.fetchCount(FILE_PROFILE, condition).toLong(),
        )
    }

    override fun isInUse(
        organisationId: UUID,
        id: UUID,
    ): Boolean =
        dsl.fetchExists(
            SETTLEMENT_ACCOUNT,
            SETTLEMENT_ACCOUNT.ORGANISATION_ID
                .eq(organisationId)
                .and(
                    SETTLEMENT_ACCOUNT.STATUS.`in`(
                        SettlementAccountStatus.PENDING.name,
                        SettlementAccountStatus.APPROVED.name,
                    ),
                ).and(
                    SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID
                        .eq(id)
                        .or(SETTLEMENT_ACCOUNT.PAYOUT_PROFILE_ID.eq(id)),
                ),
        )

    override fun retire(
        profile: FileProfile,
        actorId: UUID,
    ): FileProfile =
        checkNotNull(
            dsl
                .update(FILE_PROFILE)
                .set(FILE_PROFILE.STATUS, FileProfileStatus.RETIRED.name)
                .set(FILE_PROFILE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(FILE_PROFILE.UPDATED_BY, actorId)
                .set(FILE_PROFILE.ROW_VERSION, FILE_PROFILE.ROW_VERSION.plus(1))
                .where(FILE_PROFILE.ORGANISATION_ID.eq(profile.organisationId))
                .and(FILE_PROFILE.ID.eq(profile.id))
                .and(FILE_PROFILE.ROW_VERSION.eq(profile.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked file profile was not retired." }
            .toProfile()

    private fun FileProfileRecord.toProfile() =
        FileProfile(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            code = checkNotNull(code),
            name = checkNotNull(name),
            kind = FileKind.valueOf(checkNotNull(kind)),
            format = FileFormat.valueOf(checkNotNull(format)),
            layout = decode(checkNotNull(definition)),
            status = FileProfileStatus.valueOf(checkNotNull(status)),
            createdAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
        )

    /** The ERD's "Profile definitions"; a published format states nothing. */
    private fun encode(layout: FileLayout?): JSONB =
        JSONB.valueOf(layout?.let(mapper::writeValueAsString) ?: NO_LAYOUT)

    private fun decode(definition: JSONB): FileLayout? =
        definition
            .data()
            .takeIf { it != NO_LAYOUT }
            ?.let { mapper.readValue(it, FileLayout::class.java) }

    private companion object {
        const val NO_LAYOUT = "{}"

        /** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
        val mapper: JsonMapper =
            JsonMapper
                .builder()
                .findAndAddModules()
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .changeDefaultPropertyInclusion {
                    it.withValueInclusion(JsonInclude.Include.NON_NULL)
                }.build()
    }
}
