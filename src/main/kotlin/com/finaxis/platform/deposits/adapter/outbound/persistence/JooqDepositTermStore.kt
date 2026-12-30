package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.DepositTerm
import com.finaxis.platform.deposits.application.term.DepositTermStore
import com.finaxis.platform.deposits.application.term.DueTerm
import com.finaxis.platform.deposits.application.term.NewDepositTerm
import com.finaxis.platform.deposits.application.term.TermEnding
import com.finaxis.platform.deposits.application.term.TermMaturity
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.EarningTerm
import com.finaxis.platform.deposits.domain.TermInstruction
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `deposit_term` (`V133`); tenant-scoped throughout. */
@Component
class JooqDepositTermStore(
    private val dsl: DSLContext,
) : DepositTermStore {
    override fun place(term: NewDepositTerm): DepositTerm {
        val account = term.account
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(DEPOSIT_TERM)
                .set(DEPOSIT_TERM.ORGANISATION_ID, account.organisationId)
                .set(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID, account.id)
                .set(DEPOSIT_TERM.DEPOSIT_FAMILY, account.family.name)
                .set(DEPOSIT_TERM.DEPOSIT_PRODUCT_VERSION_ID, term.version.id)
                .set(DEPOSIT_TERM.PRINCIPAL, term.principal)
                .set(DEPOSIT_TERM.RATE_PERCENT, term.ratePercent)
                .set(DEPOSIT_TERM.DAY_COUNT, term.version.terms.dayCount.name)
                .set(
                    DEPOSIT_TERM.EARLY_INTEREST_PERCENT,
                    checkNotNull(term.version.terms.earlyInterestPercent),
                ).set(DEPOSIT_TERM.TERM_MONTHS, term.termMonths)
                .set(
                    DEPOSIT_TERM.CALL_NOTICE_DAYS,
                    term.version.terms.callNoticeDays
                        .takeIf { term.termMonths == null },
                ).set(DEPOSIT_TERM.PLACED_ON, term.placedOn)
                .set(DEPOSIT_TERM.MATURES_ON, term.maturesOn)
                .set(instructed(term.maturity))
                .set(DEPOSIT_TERM.STATUS, DepositTermStatus.RUNNING.name)
                .set(DEPOSIT_TERM.ROLLED_FROM_TERM_ID, term.rolledFromTermId)
                .set(DEPOSIT_TERM.CREATED_AT, now)
                .set(DEPOSIT_TERM.CREATED_BY, term.actorId)
                .set(DEPOSIT_TERM.UPDATED_AT, now)
                .set(DEPOSIT_TERM.UPDATED_BY, term.actorId)
                .returning(DEPOSIT_TERM.ID)
                .fetchSingle()
                .id
        return get(account.organisationId, checkNotNull(id))
    }

    override fun running(account: DepositAccount): DepositTerm? =
        dsl
            .selectTerms(
                account.organisationId,
                DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID
                    .eq(account.id)
                    .and(DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name)),
            ).forUpdate()
            .of(DEPOSIT_TERM)
            .fetchOne { it.toTerm() }

    override fun over(
        scope: InterestScope,
        day: LocalDate,
    ): List<DueTerm> =
        dsl
            .select(
                DEPOSIT_TERM.ID,
                DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_ACCOUNT.MEMBER_ID,
                DEPOSIT_TERM.TRANSFER_TO_ACCOUNT_ID,
            ).from(DEPOSIT_TERM)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_TERM.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID))
            .where(DEPOSIT_TERM.ORGANISATION_ID.eq(scope.organisationId))
            .and(DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name))
            .and(DEPOSIT_TERM.MATURES_ON.le(day))
            .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(scope.productId))
            .and(DEPOSIT_ACCOUNT.BRANCH_ID.eq(scope.branchId))
            .orderBy(DEPOSIT_TERM.ID)
            .fetch {
                DueTerm(
                    termId = checkNotNull(it.value1()),
                    depositAccountId = checkNotNull(it.value2()),
                    memberId = checkNotNull(it.value3()),
                    transferToAccountId = it.value4(),
                )
            }

    override fun instruct(
        term: DepositTerm,
        maturity: TermMaturity,
        actorId: UUID,
    ): DepositTerm = change(term, actorId, instructed(maturity))

    override fun call(
        term: DepositTerm,
        day: LocalDate,
        maturity: TermMaturity,
        actorId: UUID,
    ): DepositTerm =
        change(
            term,
            actorId,
            instructed(maturity) +
                mapOf(
                    DEPOSIT_TERM.CALLED_ON to day,
                    DEPOSIT_TERM.MATURES_ON to
                        day.plusDays(checkNotNull(term.callNoticeDays).toLong()),
                ),
        )

    override fun end(
        term: DepositTerm,
        ending: TermEnding,
        actorId: UUID,
    ): DepositTerm =
        change(
            term,
            actorId,
            mapOf(
                DEPOSIT_TERM.STATUS to ending.status.name,
                DEPOSIT_TERM.ENDED_ON to ending.on,
                DEPOSIT_TERM.FORFEITED_INTEREST to ending.forfeited,
            ),
        )

    override fun page(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositTerm> {
        val select =
            dsl.selectTerms(
                scope.organisationId,
                scope.ofFamily().and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(accountId)),
            )
        return DepositPage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(DEPOSIT_TERM.PLACED_ON.desc(), DEPOSIT_TERM.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toTerm() },
        )
    }

    private fun instructed(maturity: TermMaturity?): Map<Field<*>, Any?> =
        mapOf(
            DEPOSIT_TERM.INSTRUCTION to maturity?.instruction?.name,
            DEPOSIT_TERM.TRANSFER_TO_ACCOUNT_ID to maturity?.transferToAccountId,
            DEPOSIT_TERM.SIGNED_BY to
                maturity
                    ?.signedBy
                    ?.takeIf { it.isNotEmpty() }
                    ?.sorted()
                    ?.toTypedArray<UUID?>(),
        )

    private fun change(
        term: DepositTerm,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): DepositTerm {
        val changed =
            dsl
                .update(DEPOSIT_TERM)
                .set(values)
                .set(DEPOSIT_TERM.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_TERM.UPDATED_BY, actorId)
                .set(DEPOSIT_TERM.ROW_VERSION, DEPOSIT_TERM.ROW_VERSION.plus(1))
                .where(DEPOSIT_TERM.ORGANISATION_ID.eq(term.organisationId))
                .and(DEPOSIT_TERM.ID.eq(term.id))
                .and(DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name))
                .execute()
        check(changed == 1) { "The term does not run." }
        return get(term.organisationId, term.id)
    }

    private fun get(
        organisationId: UUID,
        id: UUID,
    ): DepositTerm =
        dsl.selectTerms(organisationId, DEPOSIT_TERM.ID.eq(id)).fetchSingle { it.toTerm() }
}

/** Every term of the accounts [nextDays] names that earns on their day named there or later. */
internal fun DSLContext.earningTerms(
    organisationId: UUID,
    nextDays: Map<UUID, LocalDate>,
): Map<UUID, List<EarningTerm>> {
    val until = DSL.least(DEPOSIT_TERM.MATURES_ON, DEPOSIT_TERM.ENDED_ON)
    return selectTerms(
        organisationId,
        DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID
            .`in`(nextDays.keys)
            .and(until.isNull.or(until.gt(nextDays.values.min()))),
    ).fetch { it.toTerm() }
        .groupBy({ it.depositAccountId }) { term ->
            term.earning().copy(until = listOfNotNull(term.maturesOn, term.endedOn).minOrNull())
        }
}

/** Terms with the currency of their account, scoped to one tenant. */
private fun DSLContext.selectTerms(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(DEPOSIT_TERM.asterisk(), DEPOSIT_PRODUCT.CURRENCY_CODE)
        .from(DEPOSIT_TERM)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_TERM.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(DEPOSIT_TERM.ORGANISATION_ID.eq(organisationId))
        .and(condition)

private fun Record.toTerm() =
    DepositTerm(
        id = checkNotNull(get(DEPOSIT_TERM.ID)),
        organisationId = checkNotNull(get(DEPOSIT_TERM.ORGANISATION_ID)),
        depositAccountId = checkNotNull(get(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID)),
        currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
        principal = checkNotNull(get(DEPOSIT_TERM.PRINCIPAL)),
        ratePercent = checkNotNull(get(DEPOSIT_TERM.RATE_PERCENT)),
        dayCount = DayCount.valueOf(checkNotNull(get(DEPOSIT_TERM.DAY_COUNT))),
        earlyInterestPercent = checkNotNull(get(DEPOSIT_TERM.EARLY_INTEREST_PERCENT)),
        termMonths = get(DEPOSIT_TERM.TERM_MONTHS),
        callNoticeDays = get(DEPOSIT_TERM.CALL_NOTICE_DAYS),
        placedOn = checkNotNull(get(DEPOSIT_TERM.PLACED_ON)),
        maturesOn = get(DEPOSIT_TERM.MATURES_ON),
        calledOn = get(DEPOSIT_TERM.CALLED_ON),
        maturity =
            get(DEPOSIT_TERM.INSTRUCTION)?.let { instruction ->
                TermMaturity(
                    TermInstruction.valueOf(instruction),
                    get(DEPOSIT_TERM.TRANSFER_TO_ACCOUNT_ID),
                    get(DEPOSIT_TERM.SIGNED_BY)?.filterNotNull().orEmpty().toSet(),
                )
            },
        status = DepositTermStatus.valueOf(checkNotNull(get(DEPOSIT_TERM.STATUS))),
        endedOn = get(DEPOSIT_TERM.ENDED_ON),
        forfeitedInterest = get(DEPOSIT_TERM.FORFEITED_INTEREST),
        rolledFromTermId = get(DEPOSIT_TERM.ROLLED_FROM_TERM_ID),
        rowVersion = checkNotNull(get(DEPOSIT_TERM.ROW_VERSION)),
    )
