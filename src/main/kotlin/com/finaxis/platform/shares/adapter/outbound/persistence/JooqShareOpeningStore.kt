package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.account.OpenableAccount
import com.finaxis.platform.shares.application.account.ShareOpeningLine
import com.finaxis.platform.shares.application.account.ShareOpeningStore
import com.finaxis.platform.shares.application.account.ShareOpeningTotal
import com.finaxis.platform.shares.application.account.StatedShareOpening
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareMovementType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The opening detail and the movements of an opening batch (`V104`, `V102`), tenant-scoped. */
@Component
class JooqShareOpeningStore(
    private val dsl: DSLContext,
) : ShareOpeningStore {
    override fun putLines(
        organisationId: UUID,
        batchId: UUID,
        lines: List<ShareOpeningLine>,
        actorId: UUID,
    ) {
        dsl
            .deleteFrom(SHARE_OPENING_LINE)
            .where(ofBatch(organisationId, batchId))
            .and(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID.`in`(lines.map { it.shareAccountId }))
            .execute()
        val now = DSL.currentOffsetDateTime()
        val inserts =
            lines.filter { it.amount.signum() > 0 }.map {
                dsl
                    .insertInto(SHARE_OPENING_LINE)
                    .set(SHARE_OPENING_LINE.ORGANISATION_ID, organisationId)
                    .set(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID, batchId)
                    .set(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID, it.shareAccountId)
                    .set(SHARE_OPENING_LINE.AMOUNT, it.amount)
                    .set(SHARE_OPENING_LINE.FIRST_PAID_ON, it.firstPaidOn)
                    .set(SHARE_OPENING_LINE.CREATED_AT, now)
                    .set(SHARE_OPENING_LINE.CREATED_BY, actorId)
                    .set(SHARE_OPENING_LINE.UPDATED_AT, now)
                    .set(SHARE_OPENING_LINE.UPDATED_BY, actorId)
            }
        dsl.batch(inserts).execute()
    }

    override fun page(
        organisationId: UUID,
        batchId: UUID,
        page: Int,
        size: Int,
    ): SharePage<StatedShareOpening> {
        val stated = ofBatch(organisationId, batchId)
        val lines =
            dsl
                .select(SHARE_OPENING_LINE.asterisk())
                .from(SHARE_OPENING_LINE)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_OPENING_LINE.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID))
                .where(stated)
                .orderBy(SHARE_ACCOUNT.ACCOUNT_NUMBER, SHARE_ACCOUNT.ID)
                .limit(size)
                .offset(page.toLong() * size)
                .fetchInto(SHARE_OPENING_LINE)
        val named = SHARE_ACCOUNT.ID.`in`(lines.map { it.shareAccountId })
        val accounts =
            dsl
                .selectAccounts(organisationId, named)
                .fetch { it.toShareAccount() }
                .associateBy { it.id }
        return SharePage(
            items =
                lines.map {
                    StatedShareOpening(
                        account = accounts.getValue(checkNotNull(it.shareAccountId)),
                        amount = checkNotNull(it.amount),
                        firstPaidOn = it.firstPaidOn,
                    )
                },
            totalItems = dsl.fetchCount(SHARE_OPENING_LINE, stated).toLong(),
        )
    }

    override fun accountsOf(
        organisationId: UUID,
        batchId: UUID,
        memberIds: Set<UUID>,
    ): List<OpenableAccount> =
        dsl
            .select(
                SHARE_ACCOUNT.MEMBER_ID,
                SHARE_ACCOUNT.SHARE_PRODUCT_ID,
                SHARE_ACCOUNT.BRANCH_ID,
                SHARE_OPENING_LINE.AMOUNT,
            ).from(SHARE_ACCOUNT)
            .leftJoin(SHARE_OPENING_LINE)
            .on(SHARE_OPENING_LINE.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID.eq(SHARE_ACCOUNT.ID))
            .and(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batchId))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_ACCOUNT.MEMBER_ID.`in`(memberIds))
            .fetch {
                OpenableAccount(
                    memberId = checkNotNull(it[SHARE_ACCOUNT.MEMBER_ID]),
                    shareProductId = checkNotNull(it[SHARE_ACCOUNT.SHARE_PRODUCT_ID]),
                    branchId = checkNotNull(it[SHARE_ACCOUNT.BRANCH_ID]),
                    amount = it[SHARE_OPENING_LINE.AMOUNT] ?: BigDecimal.ZERO,
                )
            }

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<ShareOpeningTotal> {
        val amount = DSL.sum(SHARE_OPENING_LINE.AMOUNT)
        val accounts = DSL.count()
        return dsl
            .select(SHARE_ACCOUNT.BRANCH_ID, SHARE_PRODUCT.CURRENCY_CODE, amount, accounts)
            .from(SHARE_OPENING_LINE)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_OPENING_LINE.ORGANISATION_ID))
            .and(SHARE_ACCOUNT.ID.eq(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID))
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
            .where(ofBatch(organisationId, batchId))
            .groupBy(SHARE_ACCOUNT.BRANCH_ID, SHARE_PRODUCT.CURRENCY_CODE)
            .fetch {
                ShareOpeningTotal(
                    branchId = checkNotNull(it.get(SHARE_ACCOUNT.BRANCH_ID)),
                    currencyCode = checkNotNull(it.get(SHARE_PRODUCT.CURRENCY_CODE)),
                    amount = it.get(amount),
                    accounts = it.get(accounts).toLong(),
                )
            }
    }

    override fun paidAfter(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            SHARE_OPENING_LINE,
            ofBatch(organisationId, batchId)
                .and(SHARE_OPENING_LINE.FIRST_PAID_ON.gt(openingDate)),
        )

    override fun open(posting: OpeningDetailPosting): Int {
        val reference = openingReference(posting.batchId)
        val made =
            dsl
                .insertInto(
                    SHARE_MOVEMENT,
                    SHARE_MOVEMENT.ORGANISATION_ID,
                    SHARE_MOVEMENT.SHARE_ACCOUNT_ID,
                    SHARE_MOVEMENT.MOVEMENT_TYPE,
                    SHARE_MOVEMENT.AMOUNT,
                    SHARE_MOVEMENT.VALUE_DATE,
                    SHARE_MOVEMENT.SOURCE_REFERENCE,
                    SHARE_MOVEMENT.JOURNAL_ENTRY_ID,
                    SHARE_MOVEMENT.CREATED_AT,
                    SHARE_MOVEMENT.CREATED_BY,
                ).select(
                    dsl
                        .select(
                            SHARE_OPENING_LINE.ORGANISATION_ID,
                            SHARE_OPENING_LINE.SHARE_ACCOUNT_ID,
                            DSL.`val`(ShareMovementType.OPENING.name),
                            SHARE_OPENING_LINE.AMOUNT,
                            DSL.`val`(posting.openingDate),
                            DSL.`val`(reference),
                            journalOf(posting),
                            DSL.currentOffsetDateTime(),
                            DSL.`val`(posting.actorId),
                        ).from(SHARE_OPENING_LINE)
                        .join(SHARE_ACCOUNT)
                        .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_OPENING_LINE.ORGANISATION_ID))
                        .and(SHARE_ACCOUNT.ID.eq(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID))
                        .where(ofBatch(posting.organisationId, posting.batchId))
                        .and(SHARE_ACCOUNT.STATUS.eq(ShareAccountStatus.OPEN.name)),
                ).execute()
        settle(posting, SHARE_MOVEMENT.SOURCE_REFERENCE.eq(reference))
        return made
    }

    override fun stillHeld(
        organisationId: UUID,
        batchId: UUID,
    ): Boolean =
        !dsl.fetchExists(
            dsl
                .selectOne()
                .from(SHARE_MOVEMENT)
                .join(SHARE_BALANCE)
                .on(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(SHARE_MOVEMENT.SHARE_ACCOUNT_ID))
                .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_MOVEMENT.SOURCE_REFERENCE.eq(openingReference(batchId)))
                .and(SHARE_BALANCE.PAID_AMOUNT.lt(SHARE_MOVEMENT.AMOUNT)),
        )

    override fun reverse(posting: OpeningDetailPosting): Int {
        val opening = SHARE_MOVEMENT.`as`("opening")
        val ofOpening =
            opening.ORGANISATION_ID
                .eq(posting.organisationId)
                .and(opening.SOURCE_REFERENCE.eq(openingReference(posting.batchId)))
        val made =
            dsl
                .insertInto(
                    SHARE_MOVEMENT,
                    SHARE_MOVEMENT.ORGANISATION_ID,
                    SHARE_MOVEMENT.SHARE_ACCOUNT_ID,
                    SHARE_MOVEMENT.MOVEMENT_TYPE,
                    SHARE_MOVEMENT.AMOUNT,
                    SHARE_MOVEMENT.VALUE_DATE,
                    SHARE_MOVEMENT.SOURCE_REFERENCE,
                    SHARE_MOVEMENT.JOURNAL_ENTRY_ID,
                    SHARE_MOVEMENT.REVERSES_MOVEMENT_ID,
                    SHARE_MOVEMENT.REASON,
                    SHARE_MOVEMENT.CREATED_AT,
                    SHARE_MOVEMENT.CREATED_BY,
                ).select(
                    dsl
                        .select(
                            opening.ORGANISATION_ID,
                            opening.SHARE_ACCOUNT_ID,
                            DSL.`val`(ShareMovementType.REVERSAL.name),
                            opening.AMOUNT.neg(),
                            DSL.`val`(posting.openingDate),
                            DSL.concat(
                                DSL.inline("reversal:"),
                                opening.ID.cast(String::class.java),
                            ),
                            journalOf(posting),
                            opening.ID,
                            DSL.`val`(REVERSAL_REASON),
                            DSL.currentOffsetDateTime(),
                            DSL.`val`(posting.actorId),
                        ).from(opening)
                        .join(SHARE_ACCOUNT)
                        .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(opening.ORGANISATION_ID))
                        .and(SHARE_ACCOUNT.ID.eq(opening.SHARE_ACCOUNT_ID))
                        .where(ofOpening),
                ).execute()
        settle(
            posting,
            SHARE_MOVEMENT.REVERSES_MOVEMENT_ID.`in`(
                dsl.select(opening.ID).from(opening).where(ofOpening),
            ),
        )
        return made
    }

    /** Moves the balances, the build-up starts and the totals by the [movements] just made. */
    private fun settle(
        posting: OpeningDetailPosting,
        movements: Condition,
    ) {
        val organisationId = posting.organisationId
        val made = SHARE_MOVEMENT.ORGANISATION_ID.eq(organisationId).and(movements)
        val now = DSL.currentOffsetDateTime()
        dsl
            .update(SHARE_BALANCE)
            .set(SHARE_BALANCE.PAID_AMOUNT, SHARE_BALANCE.PAID_AMOUNT.plus(SHARE_MOVEMENT.AMOUNT))
            .set(SHARE_BALANCE.LAST_MOVEMENT_ON, SHARE_MOVEMENT.VALUE_DATE)
            .set(SHARE_BALANCE.LAST_MOVEMENT_ID, SHARE_MOVEMENT.ID)
            .set(SHARE_BALANCE.UPDATED_AT, now)
            .set(SHARE_BALANCE.UPDATED_BY, posting.actorId)
            .set(SHARE_BALANCE.ROW_VERSION, SHARE_BALANCE.ROW_VERSION.plus(1))
            .from(SHARE_MOVEMENT)
            .where(made)
            .and(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
            .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(SHARE_MOVEMENT.SHARE_ACCOUNT_ID))
            .execute()
        dsl.startBuildup(
            organisationId,
            SHARE_ACCOUNT.ID.`in`(
                dsl.select(SHARE_MOVEMENT.SHARE_ACCOUNT_ID).from(SHARE_MOVEMENT).where(made),
            ),
            posting.actorId,
        )
        val sums =
            dsl
                .select(SHARE_PRODUCT.CURRENCY_CODE, DSL.sum(SHARE_MOVEMENT.AMOUNT).`as`("moved"))
                .from(SHARE_MOVEMENT)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_MOVEMENT.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(made)
                .groupBy(SHARE_PRODUCT.CURRENCY_CODE)
                .asTable("sums")
        val total = SHARE_CAPITAL_TOTAL
        dsl
            .update(total)
            .set(
                total.PAID_AMOUNT,
                total.PAID_AMOUNT.plus(sums.field("moved", BigDecimal::class.java)),
            ).set(total.UPDATED_AT, now)
            .set(total.UPDATED_BY, posting.actorId)
            .set(total.ROW_VERSION, total.ROW_VERSION.plus(1))
            .from(sums)
            .where(total.ORGANISATION_ID.eq(organisationId))
            .and(total.CURRENCY_CODE.eq(sums.field(SHARE_PRODUCT.CURRENCY_CODE)))
            .execute()
    }

    /** The journal of the account's branch; a branch the batch did not post in has none. */
    private fun journalOf(posting: OpeningDetailPosting): Field<UUID?> =
        DSL.case_(SHARE_ACCOUNT.BRANCH_ID).mapValues(
            posting.journalByBranch
                .filterKeys { it != null }
                .map { (branch, journal) -> branch to journal }
                .toMap(),
        )

    private fun ofBatch(
        organisationId: UUID,
        batchId: UUID,
    ): Condition =
        SHARE_OPENING_LINE.ORGANISATION_ID
            .eq(organisationId)
            .and(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batchId))

    private companion object {
        const val REVERSAL_REASON = "The opening balances were reversed."
    }
}
