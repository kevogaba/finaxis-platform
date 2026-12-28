package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.UNCLAIMED_ASSET_CASE
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.jooq.Record1
import org.jooq.Select
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A member's deposit accounts for the access export, and the erasure of what was typed about them
 * (ADR 0068 N16). Amounts and dates are financial records and stay.
 */
@Component
class JooqDepositPersonalData(
    private val dsl: DSLContext,
    private val accounts: DepositAccountStore,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .selectDepositAccounts(organisationId, DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId))
            .orderBy(DEPOSIT_ACCOUNT.OPENED_ON, DEPOSIT_ACCOUNT.ID)
            .fetch { it.toDepositAccount() }
            .map(::holding)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        val theirs =
            DEPOSIT_ACCOUNT.ORGANISATION_ID
                .eq(organisationId)
                .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId))
        dsl
            .update(DEPOSIT_ACCOUNT)
            .setNull(DEPOSIT_ACCOUNT.NAME)
            .setNull(DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC)
            .setNull(DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC)
            .set(DEPOSIT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_ACCOUNT.UPDATED_BY, actorId)
            .set(DEPOSIT_ACCOUNT.ROW_VERSION, DEPOSIT_ACCOUNT.ROW_VERSION.plus(1))
            .where(theirs)
            .execute()
        val ids = dsl.select(DEPOSIT_ACCOUNT.ID).from(DEPOSIT_ACCOUNT).where(theirs)
        eraseRequests(organisationId, ids, actorId)
        eraseHolds(organisationId, ids, actorId)
        eraseOffsets(organisationId, ids, actorId)
        eraseCases(organisationId, ids, actorId)
    }

    /** What was typed into a request to change an account. */
    private fun eraseRequests(
        organisationId: UUID,
        ids: Select<Record1<UUID?>>,
        actorId: UUID,
    ) {
        val request = DEPOSIT_ACCOUNT_REQUEST
        dsl
            .update(request)
            .set(request.REQUEST_REASON, ERASED_REASON)
            .set(
                request.DECISION_REASON,
                DSL
                    .`when`(request.DECISION_REASON.isNotNull, ERASED_REASON)
                    .otherwise(request.DECISION_REASON),
            ).set(
                request.HOLD_REFERENCE,
                DSL
                    .`when`(request.HOLD_REFERENCE.isNotNull, ERASED_REASON)
                    .otherwise(request.HOLD_REFERENCE),
            ).set(request.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(request.UPDATED_BY, actorId)
            .set(request.ROW_VERSION, request.ROW_VERSION.plus(1))
            .where(request.ORGANISATION_ID.eq(organisationId))
            .and(request.DEPOSIT_ACCOUNT_ID.`in`(ids))
            .execute()
    }

    /** The reference of a legal hold. */
    private fun eraseHolds(
        organisationId: UUID,
        ids: Select<Record1<UUID?>>,
        actorId: UUID,
    ) {
        dsl
            .update(DEPOSIT_HOLD)
            // Each keeps a text of its own: an account's active orders have different references.
            .set(
                DEPOSIT_HOLD.OBLIGATION_REFERENCE,
                DSL.concat(DSL.inline("$ERASED_REASON "), DEPOSIT_HOLD.ID.cast(SQLDataType.CLOB)),
            ).set(DEPOSIT_HOLD.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_HOLD.UPDATED_BY, actorId)
            .set(DEPOSIT_HOLD.ROW_VERSION, DEPOSIT_HOLD.ROW_VERSION.plus(1))
            .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_HOLD.HOLD_KIND.eq(DepositHoldKind.LEGAL.name))
            .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.`in`(ids))
            .execute()
    }

    /** What was typed into a request to pay a loan from an account. */
    private fun eraseOffsets(
        organisationId: UUID,
        ids: Select<Record1<UUID?>>,
        actorId: UUID,
    ) {
        dsl
            .update(DEPOSIT_OFFSET)
            .set(DEPOSIT_OFFSET.REQUEST_REASON, ERASED_REASON)
            .set(
                DEPOSIT_OFFSET.DECISION_REASON,
                DSL
                    .`when`(DEPOSIT_OFFSET.DECISION_REASON.isNotNull, ERASED_REASON)
                    .otherwise(DEPOSIT_OFFSET.DECISION_REASON),
            ).set(DEPOSIT_OFFSET.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_OFFSET.UPDATED_BY, actorId)
            .set(DEPOSIT_OFFSET.ROW_VERSION, DEPOSIT_OFFSET.ROW_VERSION.plus(1))
            .where(DEPOSIT_OFFSET.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID.`in`(ids))
            .execute()
    }

    /** What was typed into a case of unclaimed money. */
    private fun eraseCases(
        organisationId: UUID,
        ids: Select<Record1<UUID?>>,
        actorId: UUID,
    ) {
        val case = UNCLAIMED_ASSET_CASE
        dsl
            .update(case)
            .set(
                case.RETURN_REASON,
                DSL
                    .`when`(case.RETURN_REASON.isNotNull, ERASED_REASON)
                    .otherwise(case.RETURN_REASON),
            ).set(
                case.EXTERNAL_REFERENCE,
                DSL
                    .`when`(case.EXTERNAL_REFERENCE.isNotNull, ERASED_REASON)
                    .otherwise(case.EXTERNAL_REFERENCE),
            ).set(case.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(case.UPDATED_BY, actorId)
            .set(case.ROW_VERSION, case.ROW_VERSION.plus(1))
            .where(case.ORGANISATION_ID.eq(organisationId))
            .and(case.DEPOSIT_ACCOUNT_ID.`in`(ids))
            .execute()
    }

    private fun holding(account: DepositAccount) =
        MemberHolding(
            kind = FamilyPolicy.of(account.family).holdingKind,
            accountNumber = account.accountNumber,
            openedOn = account.openedOn,
            closedOn = account.closedOn,
            currencyCode = account.currencyCode,
            balance = DepositAmounts.atMinorUnit(account.ledgerBalance, account.currencyCode),
            entries = entries(account),
            notes = notes(account),
        )

    private fun entries(account: DepositAccount): List<MemberHoldingEntry> =
        dsl
            .selectDepositMovements(
                account.organisationId,
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account.id),
            ).orderBy(DEPOSIT_MOVEMENT.VALUE_DATE, DEPOSIT_MOVEMENT.ID)
            .fetch { toDepositMovement(it.value1(), it.value2()) }
            .map {
                MemberHoldingEntry(
                    it.valueDate,
                    it.type.name,
                    DepositAmounts.atMinorUnit(it.amount, account.currencyCode),
                    reason = null,
                )
            }

    private fun notes(account: DepositAccount): List<String> {
        val child = accounts.beneficiary(account.organisationId, account.id)
        val typed = listOfNotNull(account.name, child?.name, child?.bornOn?.toString())
        return typed +
            dsl
                .selectAccountRequests(account.organisationId, DEPOSIT_ACCOUNT.ID.eq(account.id))
                .orderBy(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT, DEPOSIT_ACCOUNT_REQUEST.ID)
                .fetch { it.toAccountRequest() }
                .flatMap {
                    listOfNotNull(it.requestReason, it.act.order?.reference, it.decisionReason)
                } + unclaimedNotes(account) + offsetNotes(account)
    }

    private fun unclaimedNotes(account: DepositAccount): List<String> =
        dsl
            .select(UNCLAIMED_ASSET_CASE.RETURN_REASON, UNCLAIMED_ASSET_CASE.EXTERNAL_REFERENCE)
            .from(UNCLAIMED_ASSET_CASE)
            .where(UNCLAIMED_ASSET_CASE.ORGANISATION_ID.eq(account.organisationId))
            .and(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .orderBy(UNCLAIMED_ASSET_CASE.ID)
            .fetch()
            .flatMap { listOfNotNull(it.value1(), it.value2()) }

    private fun offsetNotes(account: DepositAccount): List<String> =
        dsl
            .select(DEPOSIT_OFFSET.REQUEST_REASON, DEPOSIT_OFFSET.DECISION_REASON)
            .from(DEPOSIT_OFFSET)
            .where(DEPOSIT_OFFSET.ORGANISATION_ID.eq(account.organisationId))
            .and(DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .orderBy(DEPOSIT_OFFSET.ID)
            .fetch()
            .flatMap { listOfNotNull(it.value1(), it.value2()) }

    private companion object {
        const val ERASED_REASON = "[erased]"
    }
}
