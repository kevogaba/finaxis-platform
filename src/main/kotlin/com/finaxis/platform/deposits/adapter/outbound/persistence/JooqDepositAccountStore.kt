package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.application.account.ContributionPlan
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.NewDepositAccount
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountDetails
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositBeneficiary
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.jooq.tables.records.DepositAccountRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `deposit_account` and its plans (`V127`); tenant-scoped, the child's details sealed. */
@Component
class JooqDepositAccountStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : DepositAccountStore {
    override fun open(account: NewDepositAccount): DepositAccount? {
        // Before the insert, because the envelopes are bound to the row's id.
        val id = uuidV7()
        val organisation = account.product.organisationId
        val now = DSL.currentOffsetDateTime()
        val child = account.details.beneficiary
        val target = account.details.target
        val inserted =
            dsl
                .insertInto(DEPOSIT_ACCOUNT)
                .set(DEPOSIT_ACCOUNT.ID, id)
                .set(DEPOSIT_ACCOUNT.ORGANISATION_ID, organisation)
                .set(DEPOSIT_ACCOUNT.MEMBER_ID, account.memberId)
                .set(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID, account.product.id)
                .set(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY, account.product.family.name)
                .set(DEPOSIT_ACCOUNT.BRANCH_ID, account.branchId)
                .set(
                    DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
                    freeNumber(organisation, account.numberStem),
                ).set(DEPOSIT_ACCOUNT.NAME, account.details.name)
                .set(DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC, child?.sealedName(organisation, id))
                .set(DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC, child?.sealedBirth(organisation, id))
                .set(DEPOSIT_ACCOUNT.TARGET_AMOUNT, target?.amount)
                .set(DEPOSIT_ACCOUNT.TARGET_ON, target?.on)
                .set(DEPOSIT_ACCOUNT.INTEREST_ROUTE, account.interestRoute?.name)
                .set(DEPOSIT_ACCOUNT.STATUS, DepositAccountStatus.OPEN.name)
                .set(DEPOSIT_ACCOUNT.OPENED_ON, account.openedOn)
                .set(DEPOSIT_ACCOUNT.CREATED_AT, now)
                .set(DEPOSIT_ACCOUNT.CREATED_BY, account.openedBy)
                .set(DEPOSIT_ACCOUNT.UPDATED_AT, now)
                .set(DEPOSIT_ACCOUNT.UPDATED_BY, account.openedBy)
                .onConflictDoNothing()
                .execute()
        if (inserted == 0) return null
        dsl
            .insertInto(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID, id)
            .set(DEPOSIT_BALANCE.ORGANISATION_ID, organisation)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal.ZERO)
            .set(DEPOSIT_BALANCE.ACCRUED_INTEREST, BigDecimal.ZERO)
            .set(DEPOSIT_BALANCE.CREATED_AT, now)
            .set(DEPOSIT_BALANCE.CREATED_BY, account.openedBy)
            .set(DEPOSIT_BALANCE.UPDATED_AT, now)
            .set(DEPOSIT_BALANCE.UPDATED_BY, account.openedBy)
            .execute()
        return checkNotNull(dsl.lockDepositAccount(organisation, DEPOSIT_ACCOUNT.ID.eq(id)))
    }

    override fun lock(
        scope: FamilyScope,
        id: UUID,
    ): DepositAccount? =
        dsl.lockDepositAccount(
            scope.organisationId,
            DEPOSIT_ACCOUNT.ID.eq(id).and(scope.ofFamily()),
        )

    override fun changeDetails(
        account: DepositAccount,
        details: DepositAccountDetails,
        actorId: UUID,
    ) {
        val organisation = account.organisationId
        val child = details.beneficiary
        update(account, actorId) {
            it
                .set(DEPOSIT_ACCOUNT.NAME, details.name)
                .set(
                    DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC,
                    child?.sealedName(organisation, account.id),
                ).set(
                    DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC,
                    child?.sealedBirth(organisation, account.id),
                ).set(DEPOSIT_ACCOUNT.TARGET_AMOUNT, details.target?.amount)
                .set(DEPOSIT_ACCOUNT.TARGET_ON, details.target?.on)
        }
    }

    override fun chooseInterestRoute(
        account: DepositAccount,
        route: InterestRoute?,
        actorId: UUID,
    ) = update(account, actorId) { it.set(DEPOSIT_ACCOUNT.INTEREST_ROUTE, route?.name) }

    override fun changeStatus(
        account: DepositAccount,
        status: DepositAccountStatus,
        actorId: UUID,
        on: LocalDate?,
    ) = update(account, actorId) {
        it
            .set(DEPOSIT_ACCOUNT.STATUS, status.name)
            .set(
                DEPOSIT_ACCOUNT.DORMANT_SINCE,
                on.takeIf { status == DepositAccountStatus.DORMANT },
            ).set(DEPOSIT_ACCOUNT.CLOSED_ON, on.takeIf { status == DepositAccountStatus.CLOSED })
    }

    override fun seen(
        account: DepositAccount,
        on: LocalDate,
        actorId: UUID,
    ) {
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON, on)
            .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_BALANCE.UPDATED_BY, actorId)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(account.organisationId))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .execute()
    }

    override fun addPlan(
        account: DepositAccount,
        monthlyAmount: BigDecimal,
        effectiveFrom: LocalDate,
        actorId: UUID,
    ): ContributionPlan =
        dsl
            .insertInto(DEPOSIT_CONTRIBUTION_PLAN)
            .set(DEPOSIT_CONTRIBUTION_PLAN.ORGANISATION_ID, account.organisationId)
            .set(DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_ACCOUNT_ID, account.id)
            .set(DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_FAMILY, account.family.name)
            .set(DEPOSIT_CONTRIBUTION_PLAN.MONTHLY_AMOUNT, monthlyAmount)
            .set(DEPOSIT_CONTRIBUTION_PLAN.EFFECTIVE_FROM, effectiveFrom)
            .set(DEPOSIT_CONTRIBUTION_PLAN.CREATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_CONTRIBUTION_PLAN.CREATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toPlan()

    override fun beneficiary(
        organisationId: UUID,
        accountId: UUID,
    ): DepositBeneficiary? {
        val row =
            dsl
                .select(
                    DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC,
                    DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC,
                ).from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.ID.eq(accountId))
                .fetchOne()
        val name = row?.value1() ?: return null
        return DepositBeneficiary(
            name = cipher.decryptText(organisationId, nameContext(accountId), name),
            bornOn =
                LocalDate.parse(
                    cipher.decryptText(
                        organisationId,
                        bornOnContext(accountId),
                        checkNotNull(row.value2()),
                    ),
                ),
        )
    }

    private fun DepositBeneficiary.sealedName(
        organisationId: UUID,
        accountId: UUID,
    ): String = cipher.encryptText(organisationId, nameContext(accountId), name)

    private fun DepositBeneficiary.sealedBirth(
        organisationId: UUID,
        accountId: UUID,
    ): String = cipher.encryptText(organisationId, bornOnContext(accountId), bornOn.toString())

    /** [stem], or with the first counter from 2 on that no account has. */
    private fun freeNumber(
        organisationId: UUID,
        stem: String,
    ): String {
        val taken =
            dsl
                .select(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)
                .from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER.startsWith(stem))
                .fetchSet(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)
        return generateSequence(1) { it + 1 }
            .map { if (it == 1) stem else "$stem-$it" }
            .first { it !in taken }
    }

    private fun update(
        account: DepositAccount,
        actorId: UUID,
        changes: (
            UpdateSetMoreStep<DepositAccountRecord>,
        ) -> UpdateSetMoreStep<DepositAccountRecord>,
    ) {
        val stamped =
            dsl
                .update(DEPOSIT_ACCOUNT)
                .set(DEPOSIT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_ACCOUNT.UPDATED_BY, actorId)
                .set(DEPOSIT_ACCOUNT.ROW_VERSION, DEPOSIT_ACCOUNT.ROW_VERSION.plus(1))
        val updated =
            changes(stamped)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(account.organisationId))
                .and(DEPOSIT_ACCOUNT.ID.eq(account.id))
                .execute()
        check(updated == 1) { "The locked account was not changed." }
    }
}
