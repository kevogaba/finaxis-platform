package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanDues
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.RunningLoans
import com.finaxis.platform.shares.MemberIndebtedness
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.DatePart
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Reads the loans of a tenant (`V141`). */
@Component
class JooqLoanAccountStore(
    private val dsl: DSLContext,
) : LoanAccountStore,
    MemberIndebtedness {
    override fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanAccount? =
        dsl
            .selectLoans()
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.ID.eq(id))
            .fetchOne(::toLoanAccount)

    override fun list(
        organisationId: UUID,
        filter: LoanFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanAccount> {
        val shown =
            DSL.and(
                listOfNotNull(
                    LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId),
                    branches?.let(LOAN_ACCOUNT.BRANCH_ID::`in`),
                    filter.status?.let { LOAN_ACCOUNT.STATUS.eq(it.name) },
                    filter.memberId?.let(LOAN_ACCOUNT.MEMBER_ID::eq),
                    filter.branchId?.let(LOAN_ACCOUNT.BRANCH_ID::eq),
                    LOAN_BALANCE.DAYS_PAST_DUE.gt(0).takeIf { filter.late },
                    filter.loanNumber?.let { LOAN_ACCOUNT.LOAN_NUMBER.equalIgnoreCase(it.trim()) },
                    filter.productId?.let(::ofProduct),
                    filter.applicationId?.let(LOAN_ACCOUNT.LOAN_APPLICATION_ID::eq),
                    filter.daysLateFrom?.let(LOAN_BALANCE.DAYS_PAST_DUE::ge),
                    filter.daysLateTo?.let(LOAN_BALANCE.DAYS_PAST_DUE::le),
                ),
            )
        return LendingPage(
            items =
                dsl
                    .selectLoans()
                    .where(shown)
                    .orderBy(LOAN_ACCOUNT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toLoanAccount),
            totalItems = dsl.fetchCount(dsl.selectLoans().where(shown)).toLong(),
        )
    }

    private fun ofProduct(productId: UUID): Condition =
        LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID.`in`(
            DSL
                .select(LOAN_PRODUCT_VERSION.ID)
                .from(LOAN_PRODUCT_VERSION)
                .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID.eq(productId)),
        )

    override fun schedule(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanInstalment> {
        val running =
            LOAN_SCHEDULE_LINE.ORGANISATION_ID
                .eq(loan.organisationId)
                .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
                .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(loan.scheduleVersion))
        return LendingPage(
            items =
                dsl
                    .selectFrom(LOAN_SCHEDULE_LINE)
                    .where(running)
                    .orderBy(LOAN_SCHEDULE_LINE.INSTALMENT_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toInstalment),
            totalItems = dsl.fetchCount(LOAN_SCHEDULE_LINE, running).toLong(),
        )
    }

    override fun movements(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanMovement> {
        val ofLoan =
            LOAN_MOVEMENT.ORGANISATION_ID
                .eq(loan.organisationId)
                .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
        return LendingPage(
            items =
                dsl
                    .selectFrom(LOAN_MOVEMENT)
                    .where(ofLoan)
                    .orderBy(LOAN_MOVEMENT.VALUE_DATE.desc(), LOAN_MOVEMENT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toLoanMovement),
            totalItems = dsl.fetchCount(LOAN_MOVEMENT, ofLoan).toLong(),
        )
    }

    override fun movementsNamed(
        loan: LoanAccount,
        stem: String,
    ): List<LoanMovement> =
        dsl
            .selectFrom(LOAN_MOVEMENT)
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(loan.organisationId))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
            .and(
                LOAN_MOVEMENT.SOURCE_REFERENCE
                    .eq(stem)
                    .or(LOAN_MOVEMENT.SOURCE_REFERENCE.startsWith("$stem:")),
            ).orderBy(LOAN_MOVEMENT.ID)
            .fetch(::toLoanMovement)

    override fun running(
        organisationId: UUID,
        memberId: UUID,
        productVersionId: UUID,
        today: LocalDate,
        except: LoanChange?,
    ): RunningLoans {
        val loans =
            dsl.selectLoans().where(activeOf(organisationId, memberId)).fetch(::toLoanAccount)
        val staying =
            activeOf(organisationId, memberId)
                .and(except?.let { LOAN_ACCOUNT.ID.ne(it.loanId) } ?: DSL.noCondition())
        val rescheduled = except?.takeIf { it.kind.reschedules }?.loanId
        return RunningLoans(
            outstanding =
                loans.filter { it.id != except?.loanId }.sumOf { it.position.owed.principal },
            monthlyInstalments = heaviestMonths(staying, today),
            ofProduct = ofProduct(staying, productVersionId),
            // Not what the daily run last found: it may be behind the business date.
            inDefault =
                loans.filter { it.id != rescheduled }.any {
                    LoanDues.on(it, runningSchedule(it), today).daysPastDue > 0
                },
        )
    }

    override fun repaymentBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): LoanMovement? =
        dsl
            .selectFrom(LOAN_MOVEMENT)
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_MOVEMENT.JOURNAL_ENTRY_ID.eq(journalEntryId))
            .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(LoanMovementType.REPAYMENT.name))
            .fetchOne(::toLoanMovement)

    override fun runningVersions(organisationId: UUID): Set<UUID> =
        dsl
            .selectDistinct(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID)
            .from(LOAN_ACCOUNT)
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
            .fetchSet { checkNotNull(it.value1()) }

    override fun isIndebted(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean = dsl.fetchExists(LOAN_ACCOUNT, activeOf(organisationId, memberId))

    /** The most that each loan still asks for in one calendar month, added up. */
    private fun heaviestMonths(
        loans: Condition,
        today: LocalDate,
    ): BigDecimal {
        val month = DSL.trunc(LOAN_SCHEDULE_LINE.DUE_ON, DatePart.MONTH)
        val due =
            DSL.sum(
                LOAN_SCHEDULE_LINE.PRINCIPAL_DUE
                    .plus(LOAN_SCHEDULE_LINE.INTEREST_DUE)
                    .plus(LOAN_SCHEDULE_LINE.FEES_DUE),
            )
        return dsl
            .select(LOAN_ACCOUNT.ID, due)
            .from(LOAN_ACCOUNT)
            .join(LOAN_SCHEDULE_LINE)
            .on(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(LOAN_ACCOUNT.SCHEDULE_VERSION))
            .where(loans)
            .and(LOAN_SCHEDULE_LINE.DUE_ON.ge(today))
            .groupBy(LOAN_ACCOUNT.ID, month)
            .fetchGroups(LOAN_ACCOUNT.ID, due)
            .values
            .sumOf { months -> months.maxOf { checkNotNull(it) } }
    }

    private fun ofProduct(
        loans: Condition,
        productVersionId: UUID,
    ): Int {
        val asked = LOAN_PRODUCT_VERSION.`as`("asked")
        return dsl.fetchCount(
            dsl
                .select(LOAN_ACCOUNT.ID)
                .from(LOAN_ACCOUNT)
                .join(LOAN_PRODUCT_VERSION)
                .on(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(LOAN_PRODUCT_VERSION.ID.eq(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID))
                .join(asked)
                .on(asked.ORGANISATION_ID.eq(LOAN_PRODUCT_VERSION.ORGANISATION_ID))
                .and(asked.LOAN_PRODUCT_ID.eq(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID))
                .where(loans)
                .and(asked.ID.eq(productVersionId)),
        )
    }

    private fun activeOf(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        LOAN_ACCOUNT.ORGANISATION_ID
            .eq(organisationId)
            .and(LOAN_ACCOUNT.MEMBER_ID.eq(memberId))
            .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
}
