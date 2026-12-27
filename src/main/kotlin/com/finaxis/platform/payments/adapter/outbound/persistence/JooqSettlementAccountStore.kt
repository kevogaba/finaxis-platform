package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.SettlementAccountRecord
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.settlement.SettlementClosing
import com.finaxis.platform.payments.application.settlement.SettlementDecision
import com.finaxis.platform.payments.application.settlement.SettlementLedger
import com.finaxis.platform.payments.application.settlement.SettlementProposal
import com.finaxis.platform.payments.application.settlement.SettlementSettings
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountNumbers
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * `settlement_account` (`V113`); tenant-scoped throughout. The account number is sealed on the way
 * in and never read back: only its mask leaves the store.
 */
@Component
class JooqSettlementAccountStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : SettlementAccountStore {
    override fun insert(
        organisationId: UUID,
        proposal: SettlementProposal,
        ledger: SettlementLedger,
        actorId: UUID,
    ): SettlementAccount {
        // The envelope of the account number is bound to the row's id, so it is needed first.
        val id = uuidV7()
        val now = DSL.currentOffsetDateTime()
        val settings = proposal.settings
        return dsl
            .insertInto(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.ID, id)
            .set(SETTLEMENT_ACCOUNT.ORGANISATION_ID, organisationId)
            .set(SETTLEMENT_ACCOUNT.CODE, proposal.code)
            .set(SETTLEMENT_ACCOUNT.NAME, settings.name)
            .set(SETTLEMENT_ACCOUNT.KIND, proposal.kind.name)
            .set(SETTLEMENT_ACCOUNT.BRANCH_ID, proposal.branchId)
            .set(SETTLEMENT_ACCOUNT.CURRENCY_CODE, ledger.currencyCode)
            .set(SETTLEMENT_ACCOUNT.MAPPING_SET_ID, proposal.mappingSetId)
            .set(SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID, ledger.glAccountId)
            .set(SETTLEMENT_ACCOUNT.PROVIDER_CODE, proposal.providerCode)
            .set(
                SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC,
                proposal.accountNumber?.let {
                    cipher.encryptText(
                        organisationId,
                        SettlementAccountCiphertextSource.numberContext(id),
                        it,
                    )
                },
            ).set(
                SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_MASKED,
                proposal.accountNumber?.let(SettlementAccountNumbers::mask),
            ).set(SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID, settings.statementProfileId)
            .set(SETTLEMENT_ACCOUNT.PAYOUT_PROFILE_ID, settings.payoutProfileId)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, settings.statementExpected)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MINIMUM, settings.floatMinimum)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM, settings.floatMaximum)
            .set(SETTLEMENT_ACCOUNT.STATUS, SettlementAccountStatus.PENDING.name)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_BY, actorId)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_AT, now)
            .set(SETTLEMENT_ACCOUNT.CREATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.CREATED_BY, actorId)
            .set(SETTLEMENT_ACCOUNT.UPDATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toAccount()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): SettlementAccount? {
        val query =
            dsl
                .selectFrom(SETTLEMENT_ACCOUNT)
                .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SETTLEMENT_ACCOUNT.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toAccount()
    }

    override fun list(
        organisationId: UUID,
        status: SettlementAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<SettlementAccount> {
        var condition = SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId)
        status?.let { condition = condition.and(SETTLEMENT_ACCOUNT.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(SETTLEMENT_ACCOUNT)
                    .where(condition)
                    .orderBy(SETTLEMENT_ACCOUNT.CODE, SETTLEMENT_ACCOUNT.ID)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toAccount() },
            totalItems = dsl.fetchCount(SETTLEMENT_ACCOUNT, condition).toLong(),
        )
    }

    override fun decide(
        account: SettlementAccount,
        to: SettlementAccountStatus,
        actorId: UUID,
        reason: String?,
        reconciledFrom: LocalDate?,
    ): SettlementAccount =
        dsl
            .update(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.STATUS, to.name)
            .set(SETTLEMENT_ACCOUNT.RECONCILED_FROM, reconciledFrom)
            .set(SETTLEMENT_ACCOUNT.DECIDED_BY, actorId)
            .set(SETTLEMENT_ACCOUNT.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(SETTLEMENT_ACCOUNT.DECISION_REASON, reason)
            .set(
                SETTLEMENT_ACCOUNT.SELF_APPROVED,
                to == SettlementAccountStatus.APPROVED && account.proposedBy == actorId,
            ).write(account, actorId)

    override fun updateSettings(
        account: SettlementAccount,
        settings: SettlementSettings,
        actorId: UUID,
    ): SettlementAccount =
        dsl
            .update(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.NAME, settings.name)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID, settings.statementProfileId)
            .set(SETTLEMENT_ACCOUNT.PAYOUT_PROFILE_ID, settings.payoutProfileId)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, settings.statementExpected)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MINIMUM, settings.floatMinimum)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM, settings.floatMaximum)
            .write(account, actorId)

    override fun isPayingOut(account: SettlementAccount): Boolean =
        dsl.fetchExists(
            PAYOUT_BATCH,
            PAYOUT_BATCH.ORGANISATION_ID.eq(account.organisationId),
            PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID.eq(account.id),
            PAYOUT_BATCH.STATUS.`in`(UNFINISHED_BATCHES),
        )

    override fun close(
        account: SettlementAccount,
        actorId: UUID,
    ): SettlementAccount =
        dsl
            .update(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.STATUS, SettlementAccountStatus.CLOSED.name)
            .set(SETTLEMENT_ACCOUNT.CLOSED_BY, actorId)
            .set(SETTLEMENT_ACCOUNT.CLOSED_AT, DSL.currentOffsetDateTime())
            .write(account, actorId)

    /** Stamps and runs an update of the locked [account], and returns the row. */
    private fun UpdateSetMoreStep<SettlementAccountRecord>.write(
        account: SettlementAccount,
        actorId: UUID,
    ): SettlementAccount =
        checkNotNull(
            set(SETTLEMENT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(SETTLEMENT_ACCOUNT.UPDATED_BY, actorId)
                .set(SETTLEMENT_ACCOUNT.ROW_VERSION, SETTLEMENT_ACCOUNT.ROW_VERSION.plus(1))
                .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(account.organisationId))
                .and(SETTLEMENT_ACCOUNT.ID.eq(account.id))
                .and(SETTLEMENT_ACCOUNT.ROW_VERSION.eq(account.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked settlement account was not written." }
            .toAccount()

    private fun SettlementAccountRecord.toAccount() =
        SettlementAccount(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            code = checkNotNull(code),
            kind = SettlementAccountKind.valueOf(checkNotNull(kind)),
            branchId = checkNotNull(branchId),
            mappingSetId = checkNotNull(mappingSetId),
            ledger = SettlementLedger(checkNotNull(glAccountId), checkNotNull(currencyCode)),
            providerCode = providerCode,
            accountNumberMasked = accountNumberMasked,
            settings =
                SettlementSettings(
                    name = checkNotNull(name),
                    statementProfileId = statementProfileId,
                    payoutProfileId = payoutProfileId,
                    statementExpected = checkNotNull(statementExpected),
                    floatMinimum = floatMinimum,
                    floatMaximum = floatMaximum,
                ),
            status = SettlementAccountStatus.valueOf(checkNotNull(status)),
            proposedBy = checkNotNull(proposedBy),
            proposedAt = checkNotNull(proposedAt).toInstant(),
            decision =
                decidedBy?.let {
                    SettlementDecision(
                        decidedBy = it,
                        decidedAt = checkNotNull(decidedAt).toInstant(),
                        reason = decisionReason,
                        selfApproved = checkNotNull(selfApproved),
                    )
                },
            closing =
                closedBy?.let { SettlementClosing(it, checkNotNull(closedAt).toInstant()) },
            rowVersion = checkNotNull(rowVersion),
        )

    private companion object {
        val UNFINISHED_BATCHES =
            listOf(
                PayoutBatchStatus.PENDING,
                PayoutBatchStatus.APPROVED,
                PayoutBatchStatus.EXPORTED,
            ).map { it.name }
    }
}
