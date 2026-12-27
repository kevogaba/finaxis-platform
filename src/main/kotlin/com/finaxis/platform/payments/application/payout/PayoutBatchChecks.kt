package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PayoutFileLine
import com.finaxis.platform.payments.domain.PayoutFileWriter
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.payoutChannel
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A settlement account that pays by file, how, and in which layout. */
data class PayingAccount(
    val account: SettlementAccount,
    val channel: PayoutChannel,
    val fileProfileId: UUID,
)

/** What a batch must satisfy, asked when it is prepared and again when it is approved (#572). */
@Component
class PayoutBatchChecks(
    private val accounts: SettlementAccountStore,
    private val profiles: FileProfileStore,
    private val tenants: PaymentTenantLookup,
    private val mappingSets: AccountMappingSets,
) {
    /**
     * The approved account, which must pay by file and say how that file is laid out. It is held
     * until the transaction ends, so it cannot be closed under a batch.
     */
    fun payingAccount(
        organisationId: UUID,
        id: UUID,
    ): PayingAccount {
        val account =
            accounts.find(organisationId, id, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (account.status != SettlementAccountStatus.APPROVED) {
            conflict(PaymentErrors.SETTLEMENT_NOT_APPROVED, "The settlement account is not in use.")
        }
        return PayingAccount(
            account = account,
            channel =
                account.kind.payoutChannel()
                    ?: invalid(
                        PaymentErrors.BATCH_ACCOUNT_INVALID,
                        "Only a bank account or a mobile-money float pays by file.",
                    ),
            fileProfileId =
                account.settings.payoutProfileId
                    ?: conflict(
                        PaymentErrors.BATCH_PROFILE_MISSING,
                        "The settlement account has no payout file profile.",
                    ),
        )
    }

    /**
     * Requires the day open, held so until the transaction ends, and a posting rule and accounts
     * for what will be posted, or the batch would be approved and never issued. Returns the day.
     */
    fun requirePostable(account: SettlementAccount): LocalDate {
        val today = openDay(account.organisationId)
        mappingSets.requireCovers(
            organisationId = account.organisationId,
            mappingSetId = account.mappingSetId,
            eventCodes = setOf(PaymentPostingEvent.PAYOUT_ISSUED.name),
            productClass = null,
            date = today,
        )
        return today
    }

    /** The open business date, held so until the transaction ends. */
    fun openDay(organisationId: UUID): LocalDate =
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")

    /** Requires that the file of [batch] can hold every name of [lines]. */
    fun requireWritable(
        batch: PayoutBatch,
        lines: List<PayoutFileLine>,
    ) {
        write(batch, lines).fill(0)
    }

    /** The file of [batch]. */
    fun write(
        batch: PayoutBatch,
        lines: List<PayoutFileLine>,
    ): ByteArray {
        val profile = checkNotNull(profiles.find(batch.organisationId, batch.fileProfileId))
        val layout = checkNotNull(profile.layout) { "A payout profile has a layout." }
        return PayoutFileWriter.write(layout, lines, batch.currencyCode)
            ?: conflict(
                PaymentErrors.BATCH_NOT_ENCODABLE,
                "The character set of the file profile cannot hold a name in the batch.",
            )
    }
}
