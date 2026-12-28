package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberDetails
import com.finaxis.platform.member.application.MemberMatch
import com.finaxis.platform.member.application.MemberPage
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSearch
import com.finaxis.platform.member.application.MemberStatusStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberSummary
import com.finaxis.platform.member.application.NewMember
import com.finaxis.platform.member.application.StoredMemberAddress
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.Gender
import com.finaxis.platform.member.domain.MaritalStatus
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.SortField
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.MemberRecord as MemberRow

/**
 * The register in PostgreSQL. A date of birth is written and read only as a tenant-data envelope
 * bound to its row; every statement is restricted to one tenant.
 */
@Component
class JooqMemberStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberStore,
    MemberStatusStore {
    override fun insert(member: NewMember): MemberRecord {
        val details = member.details
        val now = OffsetDateTime.now()
        val id =
            checkNotNull(
                dsl
                    .insertInto(MEMBER)
                    .set(MEMBER.ORGANISATION_ID, member.organisationId)
                    .set(MEMBER.MEMBER_TYPE, member.memberType.name)
                    .set(MEMBER.STATUS, MemberStatus.DRAFT.name)
                    .set(MEMBER.HOME_BRANCH_ID, details.homeBranchId)
                    .set(MEMBER.DISPLAY_NAME, details.displayName)
                    .set(MEMBER.PREFERRED_LANGUAGE, details.preferredLanguage)
                    .set(MEMBER.IMPORT_BATCH_ID, member.importBatchId)
                    .set(MEMBER.CREATED_AT, now)
                    .set(MEMBER.CREATED_BY, member.createdBy)
                    .set(MEMBER.UPDATED_AT, now)
                    .set(MEMBER.UPDATED_BY, member.createdBy)
                    .returning(MEMBER.ID)
                    .fetchOne()
                    ?.id,
            )
        details.person?.let { insertPerson(member.organisationId, id, it, member.createdBy, now) }
        details.addresses.forEach {
            insertAddress(member.organisationId, id, it, member.createdBy, now)
        }
        return checkNotNull(find(member.organisationId, id, null))
    }

    private fun insertPerson(
        organisationId: UUID,
        id: UUID,
        person: MemberPerson,
        actorId: UUID,
        now: OffsetDateTime,
    ) {
        dsl
            .insertInto(MEMBER_PERSON)
            .set(MEMBER_PERSON.MEMBER_ID, id)
            .set(MEMBER_PERSON.ORGANISATION_ID, organisationId)
            .set(MEMBER_PERSON.FIRST_NAME, person.firstName)
            .set(MEMBER_PERSON.MIDDLE_NAME, person.middleName)
            .set(MEMBER_PERSON.LAST_NAME, person.lastName)
            .set(MEMBER_PERSON.DATE_OF_BIRTH_ENC, seal(organisationId, id, person))
            .set(MEMBER_PERSON.PLACE_OF_BIRTH, person.placeOfBirth)
            .set(MEMBER_PERSON.OCCUPATION, person.occupation)
            .set(MEMBER_PERSON.GENDER, person.gender?.name)
            .set(MEMBER_PERSON.MARITAL_STATUS, person.maritalStatus?.name)
            .set(MEMBER_PERSON.NATIONALITY, person.nationality)
            .set(MEMBER_PERSON.CREATED_AT, now)
            .set(MEMBER_PERSON.CREATED_BY, actorId)
            .set(MEMBER_PERSON.UPDATED_AT, now)
            .set(MEMBER_PERSON.UPDATED_BY, actorId)
            .execute()
    }

    override fun find(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): MemberRecord? = read(organisationId, memberId, visibleBranchIds, forUpdate = false)

    override fun lock(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): MemberRecord? = read(organisationId, memberId, visibleBranchIds, forUpdate = true)

    override fun replace(
        before: MemberRecord,
        details: MemberDetails,
        actorId: UUID,
    ): MemberRecord {
        val organisationId = before.organisationId
        val now = OffsetDateTime.now()
        val updated =
            dsl
                .update(MEMBER)
                .set(MEMBER.HOME_BRANCH_ID, details.homeBranchId)
                .set(MEMBER.DISPLAY_NAME, details.displayName)
                .set(MEMBER.PREFERRED_LANGUAGE, details.preferredLanguage)
                .set(MEMBER.UPDATED_AT, now)
                .set(MEMBER.UPDATED_BY, actorId)
                .set(MEMBER.ROW_VERSION, before.rowVersion + 1)
                .where(MEMBER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER.ID.eq(before.id))
                .and(MEMBER.ROW_VERSION.eq(before.rowVersion))
                .execute()
        check(updated == 1) { "The locked member ${before.id} changed under its lock." }
        details.person?.let { updatePerson(organisationId, before.id, it, actorId, now) }
        val kept = before.addresses.filter { it.address in details.addresses }
        val ended = before.addresses - kept.toSet()
        // Ended first: one current address per type.
        if (ended.isNotEmpty()) {
            dsl
                .update(MEMBER_ADDRESS)
                .set(MEMBER_ADDRESS.ENDED_AT, now)
                .set(MEMBER_ADDRESS.UPDATED_AT, now)
                .set(MEMBER_ADDRESS.UPDATED_BY, actorId)
                .set(MEMBER_ADDRESS.ROW_VERSION, MEMBER_ADDRESS.ROW_VERSION.plus(1))
                .where(MEMBER_ADDRESS.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_ADDRESS.ID.`in`(ended.map { it.id }))
                .execute()
        }
        val keptAddresses = kept.map { it.address }.toSet()
        details.addresses
            .filterNot { it in keptAddresses }
            .forEach { insertAddress(organisationId, before.id, it, actorId, now) }
        return checkNotNull(find(organisationId, before.id, null))
    }

    private fun updatePerson(
        organisationId: UUID,
        memberId: UUID,
        person: MemberPerson,
        actorId: UUID,
        now: OffsetDateTime,
    ) {
        dsl
            .update(MEMBER_PERSON)
            .set(MEMBER_PERSON.FIRST_NAME, person.firstName)
            .set(MEMBER_PERSON.MIDDLE_NAME, person.middleName)
            .set(MEMBER_PERSON.LAST_NAME, person.lastName)
            .set(MEMBER_PERSON.DATE_OF_BIRTH_ENC, seal(organisationId, memberId, person))
            .set(MEMBER_PERSON.PLACE_OF_BIRTH, person.placeOfBirth)
            .set(MEMBER_PERSON.OCCUPATION, person.occupation)
            .set(MEMBER_PERSON.GENDER, person.gender?.name)
            .set(MEMBER_PERSON.MARITAL_STATUS, person.maritalStatus?.name)
            .set(MEMBER_PERSON.NATIONALITY, person.nationality)
            .set(MEMBER_PERSON.UPDATED_AT, now)
            .set(MEMBER_PERSON.UPDATED_BY, actorId)
            .set(MEMBER_PERSON.ROW_VERSION, MEMBER_PERSON.ROW_VERSION.plus(1))
            .where(MEMBER_PERSON.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PERSON.MEMBER_ID.eq(memberId))
            .execute()
    }

    override fun touch(
        before: MemberRecord,
        actorId: UUID,
    ): MemberRecord = bump(before, before.mandateRule, actorId)

    override fun changeStatus(
        before: MemberRecord,
        after: MemberRecord,
        actorId: UUID,
    ): MemberRecord {
        val updated =
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, after.status.name)
                .set(MEMBER.SUBMITTED_BY, after.submittedBy)
                .set(
                    MEMBER.SUBMITTED_AT,
                    after.submittedAt?.atOffset(ZoneOffset.UTC),
                ).set(MEMBER.STATUS_REASON, after.statusReason)
                .set(MEMBER.MEMBER_NUMBER, after.memberNumber)
                .set(MEMBER.ADMITTED_ON, after.admittedOn)
                .set(MEMBER.EXITED_ON, after.exitedOn)
                .set(MEMBER.IMPORTED_EXIT_REASON, after.importedExitReason?.name)
                .set(MEMBER.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER.UPDATED_BY, actorId)
                .set(MEMBER.ROW_VERSION, before.rowVersion + 1)
                .where(MEMBER.ORGANISATION_ID.eq(before.organisationId))
                .and(MEMBER.ID.eq(before.id))
                .and(MEMBER.ROW_VERSION.eq(before.rowVersion))
                .execute()
        check(updated == 1) { "The locked member ${before.id} changed under its lock." }
        return checkNotNull(find(before.organisationId, before.id, null))
    }

    override fun setMandateRule(
        before: MemberRecord,
        rule: MandateRule,
        actorId: UUID,
    ): MemberRecord = bump(before, rule, actorId)

    private fun bump(
        before: MemberRecord,
        rule: MandateRule?,
        actorId: UUID,
    ): MemberRecord {
        val updated =
            dsl
                .update(MEMBER)
                .set(MEMBER.MANDATE_RULE, rule?.name)
                .set(MEMBER.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER.UPDATED_BY, actorId)
                .set(MEMBER.ROW_VERSION, before.rowVersion + 1)
                .where(MEMBER.ORGANISATION_ID.eq(before.organisationId))
                .and(MEMBER.ID.eq(before.id))
                .and(MEMBER.ROW_VERSION.eq(before.rowVersion))
                .execute()
        check(updated == 1) { "The locked member ${before.id} changed under its lock." }
        return checkNotNull(find(before.organisationId, before.id, null))
    }

    override fun findSummary(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
        forShare: Boolean,
    ): MemberSummary? {
        val query =
            dsl.selectFrom(MEMBER).where(visible(organisationId, memberId, visibleBranchIds))
        return (if (forShare) query.forShare().fetchOne() else query.fetchOne())?.let(::summaryOf)
    }

    override fun search(search: MemberSearch): MemberPage {
        var condition: Condition = MEMBER.ORGANISATION_ID.eq(search.organisationId)
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        search.branchId?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.eq(it)) }
        search.status?.let { condition = condition.and(MEMBER.STATUS.eq(it.name)) }
        search.memberType?.let { condition = condition.and(MEMBER.MEMBER_TYPE.eq(it.name)) }
        search.createdBy?.let { condition = condition.and(MEMBER.CREATED_BY.eq(it)) }
        if (!search.includeErased) condition = condition.and(MEMBER.ERASED_AT.isNull)
        search.match?.let { condition = condition.and(matching(search.organisationId, it)) }
        val items =
            dsl
                .selectFrom(MEMBER)
                .where(condition)
                .orderBy(orderOf(search.status))
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row -> summaryOf(row) }
        return MemberPage(items, dsl.fetchCount(MEMBER, condition).toLong())
    }

    private fun matching(
        organisationId: UUID,
        match: MemberMatch,
    ): Condition =
        when (match) {
            is MemberMatch.Number -> {
                MEMBER.MEMBER_NUMBER.eq(match.memberNumber)
            }

            // jOOQ escapes the LIKE wildcards of the fragment. No trigram index: a contains
            // match reads every name of the tenant.
            is MemberMatch.Name -> {
                MEMBER.DISPLAY_NAME.containsIgnoreCase(match.fragment)
            }

            is MemberMatch.Identifier -> {
                MEMBER.ID.`in`(
                    DSL
                        .select(MEMBER_IDENTIFIER.MEMBER_ID)
                        .from(MEMBER_IDENTIFIER)
                        .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                        .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(match.type.name))
                        .and(MEMBER_IDENTIFIER.BLIND_INDEX.eq(match.blindIndex))
                        .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull),
                )
            }
        }

    private fun summaryOf(row: MemberRow) =
        MemberSummary(
            id = checkNotNull(row.id),
            memberNumber = row.memberNumber,
            memberType = MemberType.valueOf(checkNotNull(row.memberType)),
            status = MemberStatus.valueOf(checkNotNull(row.status)),
            homeBranchId = checkNotNull(row.homeBranchId),
            displayName = checkNotNull(row.displayName),
            rowVersion = checkNotNull(row.rowVersion),
            createdBy = row.createdBy,
            createdAt = checkNotNull(row.createdAt).toInstant(),
            mandateRule = row.mandateRule?.let(MandateRule::valueOf),
            submittedAt = row.submittedAt?.toInstant(),
            erasedAt = row.erasedAt?.toInstant(),
        )

    private fun read(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
        forUpdate: Boolean,
    ): MemberRecord? {
        val query =
            dsl.selectFrom(MEMBER).where(visible(organisationId, memberId, visibleBranchIds))
        val row = (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()) ?: return null
        val summary = summaryOf(row)
        return MemberRecord(
            id = summary.id,
            organisationId = organisationId,
            memberNumber = summary.memberNumber,
            memberType = summary.memberType,
            status = summary.status,
            homeBranchId = summary.homeBranchId,
            displayName = summary.displayName,
            preferredLanguage = checkNotNull(row.preferredLanguage),
            person = personOf(organisationId, memberId),
            addresses = addressesOf(organisationId, memberId),
            mandateRule = summary.mandateRule,
            createdBy = row.createdBy,
            createdAt = summary.createdAt,
            updatedAt = checkNotNull(row.updatedAt).toInstant(),
            rowVersion = summary.rowVersion,
            erasedAt = summary.erasedAt,
            submittedBy = row.submittedBy,
            submittedAt = summary.submittedAt,
            statusReason = row.statusReason,
            admittedOn = row.admittedOn,
            exitedOn = row.exitedOn,
            importedExitReason = row.importedExitReason?.let(MemberExitKind::valueOf),
            importBatchId = row.importBatchId,
        )
    }

    private fun visible(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): Condition {
        val member = MEMBER.ORGANISATION_ID.eq(organisationId).and(MEMBER.ID.eq(memberId))
        return visibleBranchIds?.let { member.and(MEMBER.HOME_BRANCH_ID.`in`(it)) } ?: member
    }

    private fun personOf(
        organisationId: UUID,
        memberId: UUID,
    ): MemberPerson? =
        dsl
            .selectFrom(MEMBER_PERSON)
            .where(MEMBER_PERSON.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PERSON.MEMBER_ID.eq(memberId))
            .fetchOne()
            ?.let { row ->
                MemberPerson(
                    firstName = checkNotNull(row.firstName),
                    middleName = row.middleName,
                    lastName = checkNotNull(row.lastName),
                    dateOfBirth =
                        row.dateOfBirthEnc?.let {
                            LocalDate.parse(
                                cipher.decryptText(
                                    organisationId,
                                    MemberPersonCiphertextSource.dateOfBirthContext(memberId),
                                    it,
                                ),
                            )
                        },
                    placeOfBirth = row.placeOfBirth,
                    occupation = row.occupation,
                    gender = row.gender?.let(Gender::valueOf),
                    maritalStatus = row.maritalStatus?.let(MaritalStatus::valueOf),
                    nationality = row.nationality,
                )
            }

    private fun addressesOf(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredMemberAddress> =
        dsl
            .selectFrom(MEMBER_ADDRESS)
            .where(MEMBER_ADDRESS.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_ADDRESS.MEMBER_ID.eq(memberId))
            .and(MEMBER_ADDRESS.ENDED_AT.isNull)
            .orderBy(MEMBER_ADDRESS.ADDRESS_TYPE)
            .fetch { row ->
                StoredMemberAddress(
                    id = checkNotNull(row.id),
                    address =
                        MemberAddress(
                            type = AddressType.valueOf(checkNotNull(row.addressType)),
                            line1 = checkNotNull(row.line_1),
                            line2 = row.line_2,
                            locality = row.locality,
                            region = row.region,
                            postalCode = row.postalCode,
                            countryCode = checkNotNull(row.countryCode),
                        ),
                )
            }

    private fun seal(
        organisationId: UUID,
        memberId: UUID,
        person: MemberPerson,
    ): String? =
        person.dateOfBirth?.let {
            cipher.encryptText(
                organisationId,
                MemberPersonCiphertextSource.dateOfBirthContext(memberId),
                it.toString(),
            )
        }

    private fun insertAddress(
        organisationId: UUID,
        memberId: UUID,
        address: MemberAddress,
        actorId: UUID,
        now: OffsetDateTime,
    ) {
        dsl
            .insertInto(MEMBER_ADDRESS)
            .set(MEMBER_ADDRESS.ORGANISATION_ID, organisationId)
            .set(MEMBER_ADDRESS.MEMBER_ID, memberId)
            .set(MEMBER_ADDRESS.ADDRESS_TYPE, address.type.name)
            .set(MEMBER_ADDRESS.LINE_1, address.line1)
            .set(MEMBER_ADDRESS.LINE_2, address.line2)
            .set(MEMBER_ADDRESS.LOCALITY, address.locality)
            .set(MEMBER_ADDRESS.REGION, address.region)
            .set(MEMBER_ADDRESS.POSTAL_CODE, address.postalCode)
            .set(MEMBER_ADDRESS.COUNTRY_CODE, address.countryCode)
            .set(MEMBER_ADDRESS.CREATED_AT, now)
            .set(MEMBER_ADDRESS.CREATED_BY, actorId)
            .set(MEMBER_ADDRESS.UPDATED_AT, now)
            .set(MEMBER_ADDRESS.UPDATED_BY, actorId)
            .execute()
    }
}

private val QUEUED =
    setOf(MemberStatus.SUBMITTED, MemberStatus.UNDER_REVIEW, MemberStatus.APPROVED)

/** An application queue is worked oldest first. */
private fun orderOf(status: MemberStatus?): List<SortField<*>> =
    if (status in QUEUED) {
        listOf(MEMBER.SUBMITTED_AT.asc(), MEMBER.ID.asc())
    } else {
        listOf(DSL.lower(MEMBER.DISPLAY_NAME).asc(), MEMBER.ID.asc())
    }
