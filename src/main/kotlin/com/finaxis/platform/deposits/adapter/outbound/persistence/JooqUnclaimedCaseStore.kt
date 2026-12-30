package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCase
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseStore
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedNotice
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedRule
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedSettlement
import com.finaxis.platform.deposits.domain.UnclaimedAssetClass
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import com.finaxis.platform.deposits.domain.UnclaimedDestination
import com.finaxis.platform.jooq.tables.records.UnclaimedAssetCaseRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.UNCLAIMED_ASSET_CASE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Whether the account of the row has a case of unclaimed money open (`V135`). */
internal fun unclaimedCaseOpen(): Condition =
    DSL.exists(
        DSL
            .selectOne()
            .from(UNCLAIMED_ASSET_CASE)
            .where(UNCLAIMED_ASSET_CASE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
            .and(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
            .and(UNCLAIMED_ASSET_CASE.STATUS.`in`(UnclaimedCaseStatus.WAITING.map { it.name })),
    )

/** `unclaimed_asset_case` (`V135`); tenant-scoped throughout. */
@Component
class JooqUnclaimedCaseStore(
    private val dsl: DSLContext,
) : UnclaimedCaseStore {
    override fun open(
        account: DepositAccount,
        assetClass: UnclaimedAssetClass,
        presumedOn: LocalDate,
        rule: UnclaimedRule,
        actorId: UUID,
    ): UnclaimedCase {
        val case = UNCLAIMED_ASSET_CASE
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(case)
                .set(case.ORGANISATION_ID, account.organisationId)
                .set(case.DEPOSIT_ACCOUNT_ID, account.id)
                .set(case.DEPOSIT_FAMILY, account.family.name)
                .set(case.ASSET_CLASS, assetClass.name)
                .set(case.PRESUMED_ON, presumedOn)
                .set(case.PACK_VERSION_ID, rule.packVersionId)
                .set(case.DESTINATION, rule.destination.name)
                .set(case.NOTICE_DAYS, rule.noticeDays)
                .set(case.NEEDS_GENERAL_MEETING, rule.needsGeneralMeeting)
                .set(case.STATUS, UnclaimedCaseStatus.OPEN.name)
                .set(case.CREATED_AT, now)
                .set(case.CREATED_BY, actorId)
                .set(case.UPDATED_AT, now)
                .set(case.UPDATED_BY, actorId)
                .returning(case.ID)
                .fetchSingle()
                .id
        return stored(account.organisationId, checkNotNull(id))
    }

    override fun lockLast(account: DepositAccount): UnclaimedCase? =
        dsl
            .select(UNCLAIMED_ASSET_CASE.ID)
            .from(UNCLAIMED_ASSET_CASE)
            .where(UNCLAIMED_ASSET_CASE.ORGANISATION_ID.eq(account.organisationId))
            .and(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .orderBy(UNCLAIMED_ASSET_CASE.ID.desc())
            .limit(1)
            .fetchOne(UNCLAIMED_ASSET_CASE.ID)
            ?.let { lock(account.organisationId, it) }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): UnclaimedCase? =
        select(organisationId, UNCLAIMED_ASSET_CASE.ID.eq(id))
            .forUpdate()
            .of(UNCLAIMED_ASSET_CASE)
            .fetchOne { it.toCase() }

    override fun update(
        after: UnclaimedCase,
        actorId: UUID,
    ): UnclaimedCase {
        val case = UNCLAIMED_ASSET_CASE
        val now = DSL.currentOffsetDateTime()
        val none = DSL.castNull(case.PROPOSED_AT)
        val updated =
            dsl
                .update(case)
                .set(case.STATUS, after.status.name)
                .set(case.MEMBER_TOLD_ON, after.notice?.memberToldOn)
                .set(case.KIN_TOLD_ON, after.notice?.kinToldOn)
                .set(case.NOTICE_ENDS_ON, after.notice?.endsOn)
                .set(case.MEETING_DOCUMENT_ID, after.meetingDocumentId)
                .set(case.PROPOSED_BY, after.proposedBy)
                .set(
                    case.PROPOSED_AT,
                    if (after.proposedBy == null) none else DSL.coalesce(case.PROPOSED_AT, now),
                ).set(case.RETURN_REASON, after.returnReason)
                .set(case.DECIDED_BY, after.settlement?.decidedBy)
                .set(
                    case.DECIDED_AT,
                    if (after.settlement == null) none else DSL.coalesce(case.DECIDED_AT, now),
                ).set(case.SELF_APPROVED, after.settlement?.selfApproved ?: false)
                .set(case.AMOUNT, after.settlement?.amount)
                .set(case.MOVEMENT_ID, after.settlement?.movementId)
                .set(case.RESTORED_MOVEMENT_ID, after.restoredMovementId)
                .set(case.EXTERNAL_REFERENCE, after.externalReference)
                .set(case.UPDATED_AT, now)
                .set(case.UPDATED_BY, actorId)
                .set(case.ROW_VERSION, case.ROW_VERSION.plus(1))
                .where(case.ORGANISATION_ID.eq(after.organisationId))
                .and(case.ID.eq(after.id))
                .execute()
        check(updated == 1) { "The locked case was not changed." }
        return stored(after.organisationId, after.id)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): UnclaimedCase? =
        select(
            organisationId,
            UNCLAIMED_ASSET_CASE.ID.eq(id).and(visibleDepositAccounts(visibleBranchIds)),
        ).fetchOne { it.toCase() }

    override fun page(
        organisationId: UUID,
        status: UnclaimedCaseStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<UnclaimedCase> {
        val condition =
            visibleDepositAccounts(visibleBranchIds)
                .and(status?.let { UNCLAIMED_ASSET_CASE.STATUS.eq(it.name) } ?: DSL.noCondition())
        return DepositPage(
            totalItems = dsl.fetchCount(select(organisationId, condition)).toLong(),
            items =
                select(organisationId, condition)
                    .orderBy(UNCLAIMED_ASSET_CASE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toCase() },
        )
    }

    private fun stored(
        organisationId: UUID,
        id: UUID,
    ): UnclaimedCase = checkNotNull(find(organisationId, id, null))

    private fun select(
        organisationId: UUID,
        condition: Condition,
    ) = dsl
        .select(
            UNCLAIMED_ASSET_CASE,
            DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
            DEPOSIT_ACCOUNT.MEMBER_ID,
            DEPOSIT_ACCOUNT.BRANCH_ID,
            DEPOSIT_PRODUCT.CURRENCY_CODE,
        ).from(UNCLAIMED_ASSET_CASE)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(UNCLAIMED_ASSET_CASE.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(UNCLAIMED_ASSET_CASE.ORGANISATION_ID.eq(organisationId))
        .and(condition)

    private fun Record.toCase(): UnclaimedCase {
        val row = checkNotNull(get(0, UnclaimedAssetCaseRecord::class.java))
        return UnclaimedCase(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            depositAccountId = checkNotNull(row.depositAccountId),
            accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
            memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
            branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
            currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
            assetClass = UnclaimedAssetClass.valueOf(checkNotNull(row.assetClass)),
            presumedOn = checkNotNull(row.presumedOn),
            rule =
                UnclaimedRule(
                    packVersionId = checkNotNull(row.packVersionId),
                    destination = UnclaimedDestination.valueOf(checkNotNull(row.destination)),
                    noticeDays = checkNotNull(row.noticeDays),
                    needsGeneralMeeting = checkNotNull(row.needsGeneralMeeting),
                ),
            status = UnclaimedCaseStatus.valueOf(checkNotNull(row.status)),
            notice =
                row.noticeEndsOn?.let { UnclaimedNotice(row.memberToldOn, row.kinToldOn, it) },
            meetingDocumentId = row.meetingDocumentId,
            proposedBy = row.proposedBy,
            proposedAt = row.proposedAt?.toInstant(),
            returnReason = row.returnReason,
            settlement =
                row.decidedBy?.let {
                    UnclaimedSettlement(
                        decidedBy = it,
                        selfApproved = checkNotNull(row.selfApproved),
                        amount = checkNotNull(row.amount),
                        movementId = checkNotNull(row.movementId),
                        decidedAt = row.decidedAt?.toInstant(),
                    )
                },
            restoredMovementId = row.restoredMovementId,
            externalReference = row.externalReference,
            rowVersion = checkNotNull(row.rowVersion),
        )
    }
}
