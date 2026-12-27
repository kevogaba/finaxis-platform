package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.payments.application.profile.FileProfile
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementSettings
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records each successful act on the payments configuration (#568) in the transaction of the
 * write: one audit row, and its changes in the change log (ADR 0060 D9). The society's own account
 * number is masked there, and a rejection's reason is never recorded.
 */
@Component
class PaymentChangeRecorder(
    private val auditService: AuditService,
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A new file profile. Its layout is on the row, which never changes. */
    fun profileCreated(
        actorId: UUID,
        profile: FileProfile,
    ) {
        auditService.record(
            PaymentAuditCommands.profile(PaymentAuditActions.PROFILE_CREATE, actorId, profile),
        )
        record(
            actorId,
            profile,
            listOf(
                ColumnChange.added("code", profile.code),
                ColumnChange.added("name", profile.name),
                ColumnChange.added("kind", profile.kind),
                ColumnChange.added("format", profile.format),
                ColumnChange.added(STATUS, profile.status),
            ),
        )
    }

    /** A retired file profile. */
    fun profileRetired(
        actorId: UUID,
        profile: FileProfile,
    ) {
        auditService.record(
            PaymentAuditCommands.profile(PaymentAuditActions.PROFILE_RETIRE, actorId, profile),
        )
        record(
            actorId,
            profile,
            listOf(ColumnChange.modified(STATUS, FileProfileStatus.ACTIVE, profile.status)),
        )
    }

    /** A new proposal. */
    fun settlementProposed(
        actorId: UUID,
        account: SettlementAccount,
    ) {
        audit(PaymentAuditActions.SETTLEMENT_PROPOSE, actorId, account)
        record(
            actorId,
            account,
            listOf(
                ColumnChange.added("code", account.code),
                ColumnChange.added("kind", account.kind),
                ColumnChange.added("branch_id", account.branchId),
                ColumnChange.added("currency_code", account.ledger.currencyCode),
                ColumnChange.added("mapping_set_id", account.mappingSetId),
                ColumnChange.added("gl_account_id", account.ledger.glAccountId),
                ColumnChange.added("provider_code", account.providerCode),
                ColumnChange.added(
                    "account_number_enc",
                    account.accountNumberMasked,
                    sensitive = true,
                ),
                ColumnChange.added(STATUS, account.status),
            ) +
                account.settings.columns().map { (column, value) ->
                    ColumnChange.added(column, value)
                },
        )
    }

    /** A `PENDING` account became [account], approved, rejected or withdrawn. */
    fun settlementDecided(
        actorId: UUID,
        account: SettlementAccount,
    ) {
        val approved = account.status == SettlementAccountStatus.APPROVED
        val action =
            when (account.status) {
                SettlementAccountStatus.APPROVED -> PaymentAuditActions.SETTLEMENT_APPROVE
                SettlementAccountStatus.REJECTED -> PaymentAuditActions.SETTLEMENT_REJECT
                else -> PaymentAuditActions.SETTLEMENT_WITHDRAW
            }
        audit(action, actorId, account)
        record(
            actorId,
            account,
            listOf(ColumnChange.modified(STATUS, SettlementAccountStatus.PENDING, account.status)),
            approvedBy = actorId.takeIf { approved },
        )
    }

    /** The settings of an approved account changed from [before] to [after]. */
    fun settlementUpdated(
        actorId: UUID,
        before: SettlementAccount,
        after: SettlementAccount,
    ) {
        audit(PaymentAuditActions.SETTLEMENT_UPDATE, actorId, after)
        val old = before.settings.columns()
        record(
            actorId,
            after,
            after.settings.columns().map { (column, value) ->
                ColumnChange.modified(column, old[column], value)
            },
        )
    }

    /** An approved account was closed. */
    fun settlementClosed(
        actorId: UUID,
        account: SettlementAccount,
    ) {
        audit(PaymentAuditActions.SETTLEMENT_CLOSE, actorId, account)
        record(
            actorId,
            account,
            listOf(
                ColumnChange.modified(STATUS, SettlementAccountStatus.APPROVED, account.status),
            ),
        )
    }

    private fun SettlementSettings.columns(): Map<String, Any?> =
        mapOf(
            "name" to name,
            "statement_profile_id" to statementProfileId,
            "payout_profile_id" to payoutProfileId,
            "statement_expected" to statementExpected,
            "float_minimum" to floatMinimum,
            "float_maximum" to floatMaximum,
        )

    private fun audit(
        action: String,
        actorId: UUID,
        account: SettlementAccount,
    ) {
        auditService.record(PaymentAuditCommands.settlement(action, actorId, account))
    }

    private fun record(
        actorId: UUID,
        profile: FileProfile,
        columns: List<ColumnChange>,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = profile.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "FILE_PROFILE",
                entityId = profile.id,
                tableAffected = "file_profile",
                columns = columns,
            ),
        )
    }

    private fun record(
        actorId: UUID,
        account: SettlementAccount,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = account.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "SETTLEMENT_ACCOUNT",
                entityId = account.id,
                tableAffected = "settlement_account",
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "payments"
        const val STATUS = "status"
    }
}
