package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.dividend.DividendBatch
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendJournals
import com.finaxis.platform.shares.application.dividend.DividendPostingStore
import com.finaxis.platform.shares.application.dividend.DividendToPost
import com.finaxis.platform.shares.domain.DividendSplit
import com.finaxis.platform.shares.domain.ShareClass
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

private const val COMPUTED = "COMPUTED"
private const val POSTED = "POSTED"
private const val ROUTED = "ROUTED"
private const val REVERSED = "REVERSED"

/** The posting columns of `dividend_allocation` (`V106`, `V108`); tenant-scoped throughout. */
@Component
class JooqDividendPostingStore(
    private val dsl: DSLContext,
) : DividendPostingStore {
    override fun next(
        declaration: DividendDeclaration,
        limit: Int,
    ): DividendBatch? {
        val rows =
            dsl
                .select(
                    DIVIDEND_ALLOCATION.ID,
                    DIVIDEND_ALLOCATION.GROSS,
                    SHARE_ACCOUNT.MEMBER_ID,
                    SHARE_PRODUCT.ID,
                    SHARE_PRODUCT.SHARE_CLASS,
                    SHARE_PRODUCT.CURRENCY_CODE,
                ).from(DIVIDEND_ALLOCATION)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(DIVIDEND_ALLOCATION.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(counting(declaration))
                .and(DIVIDEND_ALLOCATION.STATUS.eq(COMPUTED))
                .and(DIVIDEND_ALLOCATION.GROSS.gt(BigDecimal.ZERO))
                .orderBy(SHARE_PRODUCT.ID, DIVIDEND_ALLOCATION.ID)
                .limit(limit)
                .fetch()
        val first = rows.firstOrNull() ?: return null
        val product = checkNotNull(first[SHARE_PRODUCT.ID])
        return DividendBatch(
            shareProductId = product,
            shareClass = ShareClass.valueOf(checkNotNull(first[SHARE_PRODUCT.SHARE_CLASS])),
            currencyCode = checkNotNull(first[SHARE_PRODUCT.CURRENCY_CODE]),
            allocations =
                rows.takeWhile { it[SHARE_PRODUCT.ID] == product }.map {
                    DividendToPost(
                        allocationId = checkNotNull(it[DIVIDEND_ALLOCATION.ID]),
                        memberId = checkNotNull(it[SHARE_ACCOUNT.MEMBER_ID]),
                        gross = checkNotNull(it[DIVIDEND_ALLOCATION.GROSS]),
                    )
                },
        )
    }

    override fun takenForShares(
        declaration: DividendDeclaration,
        memberIds: Set<UUID>,
    ): Map<UUID, BigDecimal> {
        val taken = DSL.sum(DIVIDEND_ALLOCATION.ARREARS_TO_SHARES)
        return dsl
            .select(SHARE_ACCOUNT.MEMBER_ID, taken)
            .from(DIVIDEND_ALLOCATION)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(DIVIDEND_ALLOCATION.ORGANISATION_ID))
            .and(SHARE_ACCOUNT.ID.eq(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID))
            .where(counting(declaration))
            .and(DIVIDEND_ALLOCATION.ARREARS_TO_SHARES.gt(BigDecimal.ZERO))
            .and(SHARE_ACCOUNT.MEMBER_ID.`in`(memberIds))
            .groupBy(SHARE_ACCOUNT.MEMBER_ID)
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
    }

    override fun posted(
        declaration: DividendDeclaration,
        splits: Map<UUID, DividendSplit>,
        journals: DividendJournals,
        actorId: UUID,
    ) {
        val written =
            dsl
                .batch(
                    splits.map { (id, split) ->
                        dsl
                            .update(DIVIDEND_ALLOCATION)
                            .set(DIVIDEND_ALLOCATION.STATUS, POSTED)
                            .set(DIVIDEND_ALLOCATION.WITHHOLDING_TAX, split.withholdingTax)
                            .set(DIVIDEND_ALLOCATION.DUES_DEDUCTED, BigDecimal.ZERO)
                            .set(DIVIDEND_ALLOCATION.ARREARS_TO_SHARES, split.arrearsToShares)
                            .set(DIVIDEND_ALLOCATION.NET, split.net)
                            .set(DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID, journals.journalId)
                            .set(DIVIDEND_ALLOCATION.TAX_JOURNAL_ENTRY_ID, journals.taxJournalId)
                            .set(DIVIDEND_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                            .set(DIVIDEND_ALLOCATION.UPDATED_BY, actorId)
                            .set(
                                DIVIDEND_ALLOCATION.ROW_VERSION,
                                DIVIDEND_ALLOCATION.ROW_VERSION.plus(1),
                            ).where(counting(declaration))
                            .and(DIVIDEND_ALLOCATION.ID.eq(id))
                            .and(DIVIDEND_ALLOCATION.STATUS.eq(COMPUTED))
                    },
                ).execute()
        check(written.all { it == 1 }) { "An allocation of the batch was not posted." }
    }

    override fun journals(declaration: DividendDeclaration): List<UUID> =
        listOf(DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID, DIVIDEND_ALLOCATION.TAX_JOURNAL_ENTRY_ID)
            .flatMap { journal ->
                dsl
                    .selectDistinct(journal)
                    .from(DIVIDEND_ALLOCATION)
                    .where(counting(declaration))
                    .and(journal.isNotNull)
                    .fetch { checkNotNull(it.value1()) }
            }.sortedBy { it.toString() }

    override fun paidOut(declaration: DividendDeclaration): Boolean =
        dsl.fetchExists(
            DIVIDEND_ALLOCATION,
            counting(declaration).and(DIVIDEND_ALLOCATION.STATUS.eq(ROUTED)),
        )

    override fun reverse(
        declaration: DividendDeclaration,
        actorId: UUID,
    ) {
        dsl
            .update(DIVIDEND_ALLOCATION)
            .set(DIVIDEND_ALLOCATION.STATUS, REVERSED)
            .set(DIVIDEND_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_ALLOCATION.UPDATED_BY, actorId)
            .set(DIVIDEND_ALLOCATION.ROW_VERSION, DIVIDEND_ALLOCATION.ROW_VERSION.plus(1))
            .where(counting(declaration))
            .and(DIVIDEND_ALLOCATION.STATUS.eq(POSTED))
            .execute()
    }

    /** The allocations of the run that counts. */
    private fun counting(declaration: DividendDeclaration): Condition =
        DIVIDEND_ALLOCATION.ORGANISATION_ID
            .eq(declaration.organisationId)
            .and(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration.id))
            .and(DIVIDEND_ALLOCATION.COMPUTATION_RUN.eq(declaration.computationRun))
}
