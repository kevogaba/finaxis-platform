package com.finaxis.platform.payments.application.settlement

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.application.profile.ProfileLock
import com.finaxis.platform.payments.application.requirePaymentCode
import com.finaxis.platform.payments.application.requirePaymentName
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.SettlementAccountNumbers
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * What a settlement account must satisfy (ADR 0067 M2, M3), checked when it is proposed and again
 * when it is approved, since the branch, the mapping set and the profiles may have changed.
 */
@Component
class SettlementAccountChecks(
    private val tenants: PaymentTenantLookup,
    private val mappingSets: AccountMappingSets,
    private val profiles: FileProfileStore,
) {
    /** The day from which the statements of an account approved now count, if there is one. */
    fun today(organisationId: UUID): LocalDate? = tenants.currentBusinessDate(organisationId)

    /**
     * Requires the open business day, held until the transaction ends: an account whose statements
     * are now expected can stop the day from ending (#582).
     */
    fun requireOpenDay(organisationId: UUID) {
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")
    }

    /** Requires a code, provider code and account number the columns can hold. */
    fun requireStorable(proposal: SettlementProposal) {
        requirePaymentCode(proposal.code)
        val provider = proposal.providerCode
        if (provider != null && (provider.isBlank() || provider.length > MAX_PROVIDER_LENGTH)) {
            invalid(PaymentErrors.SETTLEMENT_INVALID, "A provider code is 1 to 40 characters.")
        }
        if (proposal.accountNumber?.let(SettlementAccountNumbers::isValid) == false) {
            invalid(
                PaymentErrors.SETTLEMENT_INVALID,
                "An account number is 4 to 34 letters and digits, with spaces, - or / between.",
            )
        }
    }

    /**
     * The GL account the approved set [mappingSetId] settles through, in the tenant's functional
     * currency. The role `SETTLEMENT` admits no control account, whatever the kind (ADR 0061 D2).
     */
    fun ledgerOf(
        organisationId: UUID,
        mappingSetId: UUID,
    ): SettlementLedger =
        SettlementLedger(
            glAccountId =
                mappingSets.accountOf(organisationId, mappingSetId, AccountRole.SETTLEMENT)
                    ?: invalid(
                        PaymentErrors.SETTLEMENT_NOT_MAPPED,
                        "The mapping set maps no settlement account.",
                    ),
            currencyCode =
                checkNotNull(tenants.functionalCurrency(organisationId)) {
                    "Unknown organisation."
                },
        )

    /** Requires [branchId] active, and holds it so until the transaction ends. */
    fun requireActiveBranch(
        organisationId: UUID,
        branchId: UUID,
    ) {
        if (tenants.lockBranchIsActive(organisationId, branchId) != true) {
            invalid(PaymentErrors.SETTLEMENT_BRANCH, "The branch is not an active branch.")
        }
    }

    /**
     * Requires [settings] the columns can hold, with active profiles of the right kind, which it
     * holds so until the transaction ends.
     */
    fun requireSettings(
        organisationId: UUID,
        settings: SettlementSettings,
        currencyCode: String,
    ) {
        requirePaymentName(settings.name)
        val limits = listOfNotNull(settings.floatMinimum, settings.floatMaximum)
        val inOrder = limits.size < 2 || limits.first() <= limits.last()
        if (!inOrder || !limits.all { PaymentAmounts.fits(it, currencyCode) }) {
            invalid(
                PaymentErrors.SETTLEMENT_INVALID,
                "A float limit is not negative and fits the currency, and the maximum is not " +
                    "below the minimum.",
            )
        }
        if (settings.statementExpected && settings.statementProfileId == null) {
            invalid(
                PaymentErrors.SETTLEMENT_INVALID,
                "A statement is expected only with a statement profile.",
            )
        }
        // One order for every caller, so that two never wait for each other.
        listOfNotNull(
            settings.statementProfileId?.let { it to FileKind.STATEMENT },
            settings.payoutProfileId?.let { it to FileKind.PAYOUT_BATCH },
        ).sortedBy { it.first }
            .forEach { (id, kind) -> requireProfile(organisationId, id, kind) }
    }

    private fun requireProfile(
        organisationId: UUID,
        id: UUID,
        kind: FileKind,
    ) {
        val profile = profiles.find(organisationId, id, ProfileLock.SHARE)
        if (profile?.kind != kind || profile.status != FileProfileStatus.ACTIVE) {
            invalid(
                PaymentErrors.PROFILE_NOT_USABLE,
                "No active file profile of the kind ${kind.name} has this id.",
            )
        }
    }

    private companion object {
        const val MAX_PROVIDER_LENGTH = 40
    }
}
