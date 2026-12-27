package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareAccountFilter
import com.finaxis.platform.shares.application.account.ShareAccountReader
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.application.account.ShareReversal
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareMovementType
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The share sub-ledger's reads (`V102`); tenant-scoped throughout. */
@Component
class JooqShareAccountReader(
    private val dsl: DSLContext,
) : ShareAccountReader {
    override fun account(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): ShareAccount? =
        dsl
            .selectAccounts(
                organisationId,
                SHARE_ACCOUNT.ID.eq(id).and(visibleShareAccounts(visibleBranchIds)),
            ).fetchOne { it.toShareAccount() }

    override fun accounts(
        organisationId: UUID,
        filter: ShareAccountFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareAccount> {
        val matches =
            DSL.and(
                listOfNotNull(
                    visibleShareAccounts(visibleBranchIds),
                    filter.memberId?.let(SHARE_ACCOUNT.MEMBER_ID::eq),
                    filter.shareProductId?.let(SHARE_ACCOUNT.SHARE_PRODUCT_ID::eq),
                    filter.branchId?.let(SHARE_ACCOUNT.BRANCH_ID::eq),
                    filter.status?.let { SHARE_ACCOUNT.STATUS.eq(it.name) },
                ),
            )
        return SharePage(
            items =
                dsl
                    .selectAccounts(organisationId, matches)
                    .orderBy(SHARE_ACCOUNT.ACCOUNT_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toShareAccount() },
            totalItems =
                dsl
                    .fetchCount(
                        SHARE_ACCOUNT,
                        SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId).and(matches),
                    ).toLong(),
        )
    }

    override fun movement(
        organisationId: UUID,
        id: UUID,
    ): ShareMovement? =
        dsl
            .selectMovements(organisationId, SHARE_MOVEMENT.ID.eq(id))
            .fetchOne { toShareMovement(it.value1(), it.value2()) }

    override fun contributionBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): ShareMovement? =
        dsl
            .selectMovements(
                organisationId,
                SHARE_MOVEMENT.JOURNAL_ENTRY_ID
                    .eq(journalEntryId)
                    .and(SHARE_MOVEMENT.MOVEMENT_TYPE.eq(ShareMovementType.CONTRIBUTION.name)),
            ).fetchOne { toShareMovement(it.value1(), it.value2()) }

    override fun movements(
        organisationId: UUID,
        accountId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareMovement> {
        val ofAccount = SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(accountId)
        return SharePage(
            items =
                dsl
                    .selectMovements(organisationId, ofAccount)
                    .orderBy(SHARE_MOVEMENT.VALUE_DATE.desc(), SHARE_MOVEMENT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toShareMovement(it.value1(), it.value2()) },
            totalItems =
                dsl
                    .fetchCount(
                        SHARE_MOVEMENT,
                        SHARE_MOVEMENT.ORGANISATION_ID.eq(organisationId).and(ofAccount),
                    ).toLong(),
        )
    }

    override fun reversals(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareReversal> {
        val matches =
            visibleShareAccounts(visibleBranchIds)
                .and(status?.let { SHARE_REVERSAL.STATUS.eq(it.name) } ?: DSL.noCondition())
        val select = dsl.selectReversals(organisationId, matches)
        return SharePage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(SHARE_REVERSAL.PROPOSED_AT.desc(), SHARE_REVERSAL.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toShareReversal() },
        )
    }
}
