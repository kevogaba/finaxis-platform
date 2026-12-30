package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The lines of one family in a batch, scoped to its tenant. */
internal fun openingLinesOf(
    scope: FamilyScope,
    batchId: UUID,
): Condition =
    DEPOSIT_OPENING_LINE.ORGANISATION_ID
        .eq(scope.organisationId)
        .and(DEPOSIT_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batchId))
        .and(DEPOSIT_OPENING_LINE.DEPOSIT_FAMILY.eq(scope.family.name))

/**
 * The account a line is for. A line with an old number opens an account of its own, which takes the
 * line's id; one without is for the member's only account of the product.
 */
internal fun accountOfLine(): Condition =
    DEPOSIT_ACCOUNT.ORGANISATION_ID
        .eq(DEPOSIT_OPENING_LINE.ORGANISATION_ID)
        .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(DEPOSIT_OPENING_LINE.MEMBER_ID))
        .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID))
        .and(
            DEPOSIT_OPENING_LINE.LINE_REFERENCE.isNull
                .or(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_OPENING_LINE.ID)),
        )

private val OPENING = DEPOSIT_MOVEMENT.`as`("opening")

private fun openingMovements(
    scope: FamilyScope,
    batchId: UUID,
): Condition =
    OPENING.ORGANISATION_ID
        .eq(scope.organisationId)
        .and(OPENING.SOURCE_REFERENCE.eq(DepositReferences.opening(batchId)))
        .and(OPENING.DEPOSIT_FAMILY.eq(scope.family.name))

/**
 * Locks the balances a batch credited, in ascending account id, and says whether each still holds
 * what it was given beside what is pledged of it, and has earned no interest since.
 */
internal fun DSLContext.openingStillHeld(
    scope: FamilyScope,
    batchId: UUID,
): Boolean {
    val pledged =
        DSL.field(
            select(DSL.coalesce(DSL.sum(DEPOSIT_HOLD.AMOUNT), BigDecimal.ZERO))
                .from(DEPOSIT_HOLD)
                .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(OPENING.ORGANISATION_ID))
                .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(OPENING.DEPOSIT_ACCOUNT_ID))
                .and(DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name))
                .and(DEPOSIT_HOLD.HOLD_KIND.ne(DepositHoldKind.LEGAL.name)),
        )
    select(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID)
        .from(DEPOSIT_BALANCE)
        .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(scope.organisationId))
        .and(
            DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.`in`(
                select(OPENING.DEPOSIT_ACCOUNT_ID)
                    .from(OPENING)
                    .where(openingMovements(scope, batchId)),
            ),
        ).orderBy(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID)
        .forUpdate()
        .fetch()
    return !fetchExists(
        selectOne()
            .from(OPENING)
            .join(DEPOSIT_BALANCE)
            .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(OPENING.ORGANISATION_ID))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(OPENING.DEPOSIT_ACCOUNT_ID))
            .where(openingMovements(scope, batchId))
            .and(
                DEPOSIT_BALANCE.LEDGER_BALANCE
                    .minus(pledged)
                    .lt(OPENING.AMOUNT)
                    .or(
                        DEPOSIT_BALANCE.ACCRUED_INTEREST.ne(
                            DSL.coalesce(OPENING.ACCRUED_INTEREST_CHANGE, BigDecimal.ZERO),
                        ),
                    ),
            ),
    )
}

/**
 * What [posting] makes of one family's lines, and its undoing, in a few statements however many
 * lines there are.
 */
internal class DepositOpeningMovements(
    private val dsl: DSLContext,
    private val scope: FamilyScope,
    private val posting: OpeningDetailPosting,
) {
    private val lines = openingLinesOf(scope, posting.batchId)
    private val now = DSL.currentOffsetDateTime()

    /** Opens the accounts and credits them; answers how many it credited. */
    fun open(monthlyFrom: LocalDate): Int {
        openAccounts()
        openBalances()
        val credited = credit()
        settle(
            DEPOSIT_MOVEMENT.SOURCE_REFERENCE.eq(DepositReferences.opening(posting.batchId)),
        )
        recordActivity()
        agreeMonthly(monthlyFrom)
        dsl.startOpenedTerms(lines, posting)
        return credited
    }

    /** Takes back what [open] credited; answers how many movements it made. */
    fun reverse(): Int {
        val made =
            dsl
                .insertInto(
                    DEPOSIT_MOVEMENT,
                    DEPOSIT_MOVEMENT.ORGANISATION_ID,
                    DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                    DEPOSIT_MOVEMENT.DEPOSIT_FAMILY,
                    DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                    DEPOSIT_MOVEMENT.AMOUNT,
                    DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE,
                    DEPOSIT_MOVEMENT.VALUE_DATE,
                    DEPOSIT_MOVEMENT.SOURCE_REFERENCE,
                    DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID,
                    DEPOSIT_MOVEMENT.REVERSES_MOVEMENT_ID,
                    DEPOSIT_MOVEMENT.CREATED_AT,
                    DEPOSIT_MOVEMENT.CREATED_BY,
                ).select(
                    dsl
                        .select(
                            OPENING.ORGANISATION_ID,
                            OPENING.DEPOSIT_ACCOUNT_ID,
                            OPENING.DEPOSIT_FAMILY,
                            DSL.`val`(DepositMovementType.REVERSAL.name),
                            OPENING.AMOUNT.neg(),
                            OPENING.ACCRUED_INTEREST_CHANGE.neg(),
                            DSL.`val`(posting.openingDate),
                            DSL.concat(
                                DSL.inline(DepositReferences.REVERSAL),
                                OPENING.ID.cast(String::class.java),
                            ),
                            journal(),
                            OPENING.ID,
                            now,
                            DSL.`val`(posting.actorId),
                        ).from(OPENING)
                        .join(DEPOSIT_ACCOUNT)
                        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(OPENING.ORGANISATION_ID))
                        .and(DEPOSIT_ACCOUNT.ID.eq(OPENING.DEPOSIT_ACCOUNT_ID))
                        .where(openingMovements(scope, posting.batchId)),
                ).execute()
        settle(
            DEPOSIT_MOVEMENT.REVERSES_MOVEMENT_ID.`in`(
                dsl
                    .select(OPENING.ID)
                    .from(OPENING)
                    .where(openingMovements(scope, posting.batchId)),
            ),
        )
        dsl.endOpenedTerms(lines, posting)
        undoMonthly()
        closeOpened()
        return made
    }

    /** The number of each new account: the line's stem, and a counter from the second one on. */
    private fun accountNumber(): Field<String?> {
        val earlier = DEPOSIT_ACCOUNT.`as`("earlier")
        val counter =
            DSL
                .rowNumber()
                .over()
                .partitionBy(DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM)
                .orderBy(DEPOSIT_OPENING_LINE.LINE_REFERENCE, DEPOSIT_OPENING_LINE.ID)
                .plus(
                    // The member's other accounts of the product are those with the same stem.
                    DSL.field(
                        dsl
                            .selectCount()
                            .from(earlier)
                            .where(earlier.ORGANISATION_ID.eq(DEPOSIT_OPENING_LINE.ORGANISATION_ID))
                            .and(earlier.MEMBER_ID.eq(DEPOSIT_OPENING_LINE.MEMBER_ID))
                            .and(
                                earlier.DEPOSIT_PRODUCT_ID
                                    .eq(DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID),
                            ),
                    ),
                )
        return DSL
            .`when`(counter.eq(1), DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM)
            .otherwise(
                DSL.concat(
                    DEPOSIT_OPENING_LINE.ACCOUNT_NUMBER_STEM,
                    DSL.inline("-"),
                    counter.cast(String::class.java),
                ),
            )
    }

    /** One account for each line whose account does not exist yet, which takes the line's id. */
    private fun openAccounts() {
        dsl
            .insertInto(
                DEPOSIT_ACCOUNT,
                DEPOSIT_ACCOUNT.ID,
                DEPOSIT_ACCOUNT.ORGANISATION_ID,
                DEPOSIT_ACCOUNT.MEMBER_ID,
                DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID,
                DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
                DEPOSIT_ACCOUNT.BRANCH_ID,
                DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
                DEPOSIT_ACCOUNT.STATUS,
                DEPOSIT_ACCOUNT.OPENED_ON,
                DEPOSIT_ACCOUNT.CREATED_AT,
                DEPOSIT_ACCOUNT.CREATED_BY,
                DEPOSIT_ACCOUNT.UPDATED_AT,
                DEPOSIT_ACCOUNT.UPDATED_BY,
            ).select(
                dsl
                    .select(
                        DEPOSIT_OPENING_LINE.ID,
                        DEPOSIT_OPENING_LINE.ORGANISATION_ID,
                        DEPOSIT_OPENING_LINE.MEMBER_ID,
                        DEPOSIT_OPENING_LINE.DEPOSIT_PRODUCT_ID,
                        DEPOSIT_OPENING_LINE.DEPOSIT_FAMILY,
                        DEPOSIT_OPENING_LINE.BRANCH_ID,
                        accountNumber(),
                        DSL.`val`(DepositAccountStatus.OPEN.name),
                        DSL.`val`(posting.openingDate),
                        now,
                        DSL.`val`(posting.actorId),
                        now,
                        DSL.`val`(posting.actorId),
                    ).from(DEPOSIT_OPENING_LINE)
                    .where(lines)
                    .andNotExists(dsl.selectOne().from(DEPOSIT_ACCOUNT).where(accountOfLine())),
            ).execute()
    }

    private fun openBalances() {
        dsl
            .insertInto(
                DEPOSIT_BALANCE,
                DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_BALANCE.ORGANISATION_ID,
                DEPOSIT_BALANCE.LEDGER_BALANCE,
                DEPOSIT_BALANCE.ACCRUED_INTEREST,
                DEPOSIT_BALANCE.CREATED_AT,
                DEPOSIT_BALANCE.CREATED_BY,
                DEPOSIT_BALANCE.UPDATED_AT,
                DEPOSIT_BALANCE.UPDATED_BY,
            ).select(
                dsl
                    .select(
                        DEPOSIT_ACCOUNT.ID,
                        DEPOSIT_ACCOUNT.ORGANISATION_ID,
                        DSL.inline(BigDecimal.ZERO),
                        DSL.inline(BigDecimal.ZERO),
                        now,
                        DSL.`val`(posting.actorId),
                        now,
                        DSL.`val`(posting.actorId),
                    ).from(DEPOSIT_OPENING_LINE)
                    .join(DEPOSIT_ACCOUNT)
                    .on(accountOfLine())
                    .where(lines),
            ).onConflictDoNothing()
            .execute()
    }

    private fun credit(): Int =
        dsl
            .insertInto(
                DEPOSIT_MOVEMENT,
                DEPOSIT_MOVEMENT.ORGANISATION_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_FAMILY,
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                DEPOSIT_MOVEMENT.AMOUNT,
                DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE,
                DEPOSIT_MOVEMENT.VALUE_DATE,
                DEPOSIT_MOVEMENT.SOURCE_REFERENCE,
                DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID,
                DEPOSIT_MOVEMENT.CREATED_AT,
                DEPOSIT_MOVEMENT.CREATED_BY,
            ).select(
                dsl
                    .select(
                        DEPOSIT_ACCOUNT.ORGANISATION_ID,
                        DEPOSIT_ACCOUNT.ID,
                        DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
                        DSL.`val`(DepositMovementType.OPENING.name),
                        DEPOSIT_OPENING_LINE.AMOUNT,
                        DEPOSIT_OPENING_LINE.ACCRUED_INTEREST,
                        DSL.`val`(posting.openingDate),
                        DSL.`val`(DepositReferences.opening(posting.batchId)),
                        journal(),
                        now,
                        DSL.`val`(posting.actorId),
                    ).from(DEPOSIT_OPENING_LINE)
                    .join(DEPOSIT_ACCOUNT)
                    .on(accountOfLine())
                    .where(lines)
                    // The journal the line was counted in is its branch's.
                    .and(DEPOSIT_ACCOUNT.BRANCH_ID.eq(DEPOSIT_OPENING_LINE.BRANCH_ID))
                    .and(DEPOSIT_ACCOUNT.STATUS.ne(DepositAccountStatus.CLOSED.name)),
            ).execute()

    /** Moves each balance by the one of [movements] on its account. */
    private fun settle(movements: Condition) {
        dsl
            .update(DEPOSIT_BALANCE)
            .set(
                DEPOSIT_BALANCE.LEDGER_BALANCE,
                DEPOSIT_BALANCE.LEDGER_BALANCE.plus(DEPOSIT_MOVEMENT.AMOUNT),
            ).set(
                DEPOSIT_BALANCE.ACCRUED_INTEREST,
                DEPOSIT_BALANCE.ACCRUED_INTEREST.plus(
                    DSL.coalesce(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE, BigDecimal.ZERO),
                ),
            ).set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, DEPOSIT_MOVEMENT.ID)
            .set(DEPOSIT_BALANCE.UPDATED_AT, now)
            .set(DEPOSIT_BALANCE.UPDATED_BY, posting.actorId)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(scope.organisationId))
            .and(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY.eq(scope.family.name))
            .and(movements)
            .and(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
            .execute()
    }

    /**
     * Without a stated last use the opening date is one, so dormancy counts from it. The interest
     * up to that date came in with the line, so an account that earns does from the day after.
     */
    private fun recordActivity() {
        dsl
            .update(DEPOSIT_BALANCE)
            .set(
                DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON,
                DSL.coalesce(DEPOSIT_OPENING_LINE.LAST_ACTIVITY_ON, posting.openingDate),
            ).set(
                DEPOSIT_BALANCE.ACCRUED_TO,
                posting.openingDate.takeIf {
                    FamilyPolicy.of(scope.family).accruingTypes.isNotEmpty()
                },
            ).from(DEPOSIT_OPENING_LINE.join(DEPOSIT_ACCOUNT).on(accountOfLine()))
            .where(lines)
            .and(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
            .execute()
    }

    private fun agreeMonthly(from: LocalDate) {
        dsl
            .insertInto(
                DEPOSIT_CONTRIBUTION_PLAN,
                DEPOSIT_CONTRIBUTION_PLAN.ORGANISATION_ID,
                DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_FAMILY,
                DEPOSIT_CONTRIBUTION_PLAN.MONTHLY_AMOUNT,
                DEPOSIT_CONTRIBUTION_PLAN.EFFECTIVE_FROM,
                DEPOSIT_CONTRIBUTION_PLAN.CREATED_AT,
                DEPOSIT_CONTRIBUTION_PLAN.CREATED_BY,
            ).select(
                dsl
                    .select(
                        DEPOSIT_ACCOUNT.ORGANISATION_ID,
                        DEPOSIT_ACCOUNT.ID,
                        DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
                        DEPOSIT_OPENING_LINE.MONTHLY_AMOUNT,
                        DSL.`val`(from),
                        now,
                        DSL.`val`(posting.actorId),
                    ).from(DEPOSIT_OPENING_LINE)
                    .join(DEPOSIT_ACCOUNT)
                    .on(accountOfLine())
                    .where(lines)
                    .and(DEPOSIT_OPENING_LINE.MONTHLY_AMOUNT.isNotNull),
            ).execute()
    }

    /**
     * Agrees again, from the same month, to what held before each monthly amount [agreeMonthly]
     * recorded, or to nothing. One agreed since for that month stands. A plan has no reference to
     * the batch, but it was made at the same instant as the account's opening movement.
     */
    private fun undoMonthly() {
        val plan = DEPOSIT_CONTRIBUTION_PLAN.`as`("plan")
        val before = DEPOSIT_CONTRIBUTION_PLAN.`as`("before")
        val since = DEPOSIT_CONTRIBUTION_PLAN.`as`("since")
        val agreedBefore =
            DSL.field(
                dsl
                    .select(before.MONTHLY_AMOUNT)
                    .from(before)
                    .where(before.ORGANISATION_ID.eq(plan.ORGANISATION_ID))
                    .and(before.DEPOSIT_ACCOUNT_ID.eq(plan.DEPOSIT_ACCOUNT_ID))
                    .and(
                        DSL
                            .row(before.EFFECTIVE_FROM, before.ID)
                            .lt(plan.EFFECTIVE_FROM, plan.ID),
                    ).orderBy(before.EFFECTIVE_FROM.desc(), before.ID.desc())
                    .limit(1),
            )
        dsl
            .insertInto(
                DEPOSIT_CONTRIBUTION_PLAN,
                DEPOSIT_CONTRIBUTION_PLAN.ORGANISATION_ID,
                DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_FAMILY,
                DEPOSIT_CONTRIBUTION_PLAN.MONTHLY_AMOUNT,
                DEPOSIT_CONTRIBUTION_PLAN.EFFECTIVE_FROM,
                DEPOSIT_CONTRIBUTION_PLAN.CREATED_AT,
                DEPOSIT_CONTRIBUTION_PLAN.CREATED_BY,
            ).select(
                dsl
                    .select(
                        plan.ORGANISATION_ID,
                        plan.DEPOSIT_ACCOUNT_ID,
                        plan.DEPOSIT_FAMILY,
                        DSL.coalesce(agreedBefore, BigDecimal.ZERO),
                        plan.EFFECTIVE_FROM,
                        now,
                        DSL.`val`(posting.actorId),
                    ).from(plan)
                    .join(OPENING)
                    .on(OPENING.ORGANISATION_ID.eq(plan.ORGANISATION_ID))
                    .and(OPENING.DEPOSIT_ACCOUNT_ID.eq(plan.DEPOSIT_ACCOUNT_ID))
                    .and(OPENING.CREATED_AT.eq(plan.CREATED_AT))
                    .where(openingMovements(scope, posting.batchId))
                    .andNotExists(
                        dsl
                            .selectOne()
                            .from(since)
                            .where(since.ORGANISATION_ID.eq(plan.ORGANISATION_ID))
                            .and(since.DEPOSIT_ACCOUNT_ID.eq(plan.DEPOSIT_ACCOUNT_ID))
                            .and(since.EFFECTIVE_FROM.eq(plan.EFFECTIVE_FROM))
                            .and(since.ID.gt(plan.ID)),
                    ),
            ).execute()
    }

    /** An account of its own for each line would otherwise be left empty by the next batch. */
    private fun closeOpened() {
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, DepositAccountStatus.CLOSED.name)
            .set(DEPOSIT_ACCOUNT.CLOSED_ON, posting.openingDate)
            .setNull(DEPOSIT_ACCOUNT.DORMANT_SINCE)
            .set(DEPOSIT_ACCOUNT.UPDATED_AT, now)
            .set(DEPOSIT_ACCOUNT.UPDATED_BY, posting.actorId)
            .set(DEPOSIT_ACCOUNT.ROW_VERSION, DEPOSIT_ACCOUNT.ROW_VERSION.plus(1))
            .from(DEPOSIT_OPENING_LINE)
            .where(lines)
            .and(DEPOSIT_OPENING_LINE.LINE_REFERENCE.isNotNull)
            .and(accountOfLine())
            .andExists(
                dsl
                    .selectOne()
                    .from(DEPOSIT_BALANCE)
                    .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                    .and(DEPOSIT_BALANCE.LEDGER_BALANCE.eq(BigDecimal.ZERO)),
            ).andNotExists(
                dsl
                    .selectOne()
                    .from(DEPOSIT_HOLD)
                    .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                    .and(DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name)),
            ).execute()
    }

    /** The journal of the account's branch; a branch the batch did not post in has none. */
    private fun journal(): Field<UUID?> =
        DSL.case_(DEPOSIT_ACCOUNT.BRANCH_ID).mapValues(
            posting.journalByBranch
                .filterKeys { it != null }
                .map { (branch, journal) -> branch to journal }
                .toMap(),
        )
}

/** Starts the terms the accounts of [lines] are in, which earn from the day after the opening. */
private fun DSLContext.startOpenedTerms(
    lines: Condition,
    posting: OpeningDetailPosting,
) {
    val now = DSL.currentOffsetDateTime()
    val version = DEPOSIT_PRODUCT_VERSION
    val line = DEPOSIT_OPENING_LINE
    val fixed = line.TERM_MATURES_ON.isNotNull
    insertInto(
        DEPOSIT_TERM,
        DEPOSIT_TERM.ORGANISATION_ID,
        DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID,
        DEPOSIT_TERM.DEPOSIT_FAMILY,
        DEPOSIT_TERM.DEPOSIT_PRODUCT_VERSION_ID,
        DEPOSIT_TERM.PRINCIPAL,
        DEPOSIT_TERM.RATE_PERCENT,
        DEPOSIT_TERM.DAY_COUNT,
        DEPOSIT_TERM.EARLY_INTEREST_PERCENT,
        DEPOSIT_TERM.TERM_MONTHS,
        DEPOSIT_TERM.CALL_NOTICE_DAYS,
        DEPOSIT_TERM.PLACED_ON,
        DEPOSIT_TERM.MATURES_ON,
        DEPOSIT_TERM.INSTRUCTION,
        DEPOSIT_TERM.STATUS,
        DEPOSIT_TERM.CREATED_AT,
        DEPOSIT_TERM.CREATED_BY,
        DEPOSIT_TERM.UPDATED_AT,
        DEPOSIT_TERM.UPDATED_BY,
    ).select(
        select(
            DEPOSIT_ACCOUNT.ORGANISATION_ID,
            DEPOSIT_ACCOUNT.ID,
            DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
            version.ID,
            line.AMOUNT,
            line.TERM_RATE_PERCENT,
            version.DAY_COUNT,
            version.EARLY_INTEREST_PERCENT,
            DSL.`when`(fixed, monthsOf(line.TERM_PLACED_ON, line.TERM_MATURES_ON)),
            DSL.`when`(fixed.not(), version.CALL_NOTICE_DAYS),
            line.TERM_PLACED_ON,
            line.TERM_MATURES_ON,
            line.TERM_INSTRUCTION,
            DSL.`val`(DepositTermStatus.RUNNING.name),
            now,
            DSL.`val`(posting.actorId),
            now,
            DSL.`val`(posting.actorId),
        ).from(line)
            .join(DEPOSIT_ACCOUNT)
            .on(accountOfLine())
            .join(version)
            .on(version.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(version.ID.eq(line.TERM_PRODUCT_VERSION_ID))
            .where(lines),
    ).execute()
}

/** Ends the terms the accounts of [lines] came in with, on the day they came in. */
private fun DSLContext.endOpenedTerms(
    lines: Condition,
    posting: OpeningDetailPosting,
) {
    update(DEPOSIT_TERM)
        .set(DEPOSIT_TERM.STATUS, DepositTermStatus.ENDED.name)
        .set(DEPOSIT_TERM.ENDED_ON, posting.openingDate)
        .set(DEPOSIT_TERM.UPDATED_AT, DSL.currentOffsetDateTime())
        .set(DEPOSIT_TERM.UPDATED_BY, posting.actorId)
        .set(DEPOSIT_TERM.ROW_VERSION, DEPOSIT_TERM.ROW_VERSION.plus(1))
        .where(DEPOSIT_TERM.ORGANISATION_ID.eq(posting.organisationId))
        .and(DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name))
        .and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.`in`(accountsInTerm(lines)))
        .execute()
}

/** The accounts of the [lines] that state a term: each has an old number, and so the line's id. */
private fun accountsInTerm(lines: Condition) =
    DSL
        .select(DEPOSIT_OPENING_LINE.ID)
        .from(DEPOSIT_OPENING_LINE)
        .where(lines)
        .and(DEPOSIT_OPENING_LINE.TERM_PLACED_ON.isNotNull)

/**
 * The most months that placing on [from] could have been for without going past [until], and one
 * for less: the end of a shorter month counts as whole, as it does where a term is placed.
 */
private fun monthsOf(
    from: Field<LocalDate?>,
    until: Field<LocalDate?>,
): Field<Int> =
    DSL.field(
        "(SELECT greatest(1, CASE WHEN {1} + pg_catalog.make_interval(0, span.months) > {0} " +
            "THEN span.months - 1 ELSE span.months END) FROM (SELECT " +
            "((extract(year FROM {0}) - extract(year FROM {1})) * 12 " +
            "+ extract(month FROM {0}) - extract(month FROM {1}))::int AS months) span)",
        SQLDataType.INTEGER.notNull(),
        until,
        from,
    )
