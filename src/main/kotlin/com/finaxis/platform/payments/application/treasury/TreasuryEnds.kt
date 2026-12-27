package com.finaxis.platform.payments.application.treasury

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.application.till.TillSessionStore
import com.finaxis.platform.payments.application.till.TillStore
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Where a transfer leaves from or goes to, as it stands now. */
sealed interface EndPlace {
    /** The branch whose books hold it. */
    val branchId: UUID

    /** The name it has in the ledger. */
    val code: String

    /** Whether it is of a kind money moves between here, and in use. */
    val usable: Boolean

    /** A till. */
    data class Vault(
        val till: Till,
    ) : EndPlace {
        override val branchId: UUID get() = till.branchId
        override val code: String get() = till.code
        override val usable: Boolean
            get() = till.kind == TillKind.VAULT && till.status == TillStatus.ACTIVE
    }

    /** A settlement account. Cheques clear by an act of their own (#580). */
    data class Account(
        val account: SettlementAccount,
    ) : EndPlace {
        override val branchId: UUID get() = account.branchId
        override val code: String get() = account.code
        override val usable: Boolean
            get() =
                account.kind != SettlementAccountKind.CHEQUE_CLEARING &&
                    account.status == SettlementAccountStatus.APPROVED
    }
}

/** Finds and holds the ends of a treasury transfer, and holds them to its rules (M10). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class TreasuryEnds(
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val accounts: SettlementAccountStore,
    private val tenants: PaymentTenantLookup,
    private val mappingSets: AccountMappingSets,
) {
    /** What [end] is, or null when the tenant has no such till or account. */
    fun find(
        organisationId: UUID,
        end: TreasuryEnd,
    ): EndPlace? =
        when (end) {
            is TreasuryEnd.Vault -> tills.find(organisationId, end.id)?.let(EndPlace::Vault)
            is TreasuryEnd.Account -> accounts.find(organisationId, end.id)?.let(EndPlace::Account)
        }

    /** The open business date, held so until the transaction ends. */
    fun openDay(organisationId: UUID): LocalDate =
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")

    /**
     * Requires two different ends in use, one of them an account, that keep money on its way in
     * one ledger account; and an amount the currency can hold. The accounts are held until the
     * transaction ends, so that one is not closed under a transfer.
     */
    fun requireUsable(
        organisationId: UUID,
        transfer: NewTreasuryTransfer,
    ) {
        val ends = listOf(transfer.from, transfer.to)
        if (transfer.from == transfer.to || ends.all { it is TreasuryEnd.Vault }) {
            invalidEnds("Money moves between two places, one of them a bank account or float.")
        }
        ends
            .filterIsInstance<TreasuryEnd.Account>()
            .sortedBy { it.id }
            .forEach { accounts.find(organisationId, it.id, forUpdate = true) }
        val places = ends.map { find(organisationId, it) }
        if (places.any { it?.usable != true }) {
            invalidEnds("Each end is a vault, a bank account or a float in use.")
        }
        val currency = checkNotNull(tenants.functionalCurrency(organisationId))
        if (transfer.amount.signum() <= 0 || !PaymentAmounts.fits(transfer.amount, currency)) {
            invalidEnds("The amount is above zero in the currency of the society.")
        }
        requireSharedTransit(organisationId, places.filterNotNull())
    }

    /**
     * Requires that [places] keep money on its way in one ledger account. A tenant may choose
     * another mapping set at any time, so it is asked again when the money leaves.
     */
    fun requireSharedTransit(
        organisationId: UUID,
        places: List<EndPlace>,
    ) {
        val transit = places.map { transitAccount(organisationId, it) }
        if (null in transit || transit.distinct().size != 1) {
            conflict(
                PaymentErrors.TRANSIT_NOT_MAPPED,
                "The mapping sets of both ends must map TRANSIT to one account.",
            )
        }
    }

    /** The mapping set that says where money at [place] is booked. */
    fun mappingSetOf(
        organisationId: UUID,
        place: EndPlace,
    ): UUID =
        when (place) {
            is EndPlace.Account -> {
                place.account.mappingSetId
            }

            is EndPlace.Vault -> {
                tenants.paymentsMappingSetId(organisationId)
                    ?: conflict(
                        PaymentErrors.MAPPING_SET_MISSING,
                        "The tenant setting payments_mapping_set_id is not set.",
                    )
            }
        }

    /**
     * Requires that what arrives at [place] leaves the account that [sentJournalId] put it in: a
     * tenant may have chosen another mapping set since.
     */
    fun requireSameTransit(
        organisationId: UUID,
        place: EndPlace,
        sentJournalId: UUID,
    ) {
        val filled = mappingSets.accountPosted(organisationId, sentJournalId, AccountRole.TRANSIT)
        if (filled == null || filled != transitAccount(organisationId, place)) {
            conflict(
                PaymentErrors.TRANSIT_NOT_MAPPED,
                "The mapping set does not map TRANSIT to the account the money is in.",
            )
        }
    }

    /**
     * Locks the vault [tillId] and its session of [today]; [holder] must hold it when stated.
     */
    fun holdVault(
        organisationId: UUID,
        tillId: UUID,
        today: LocalDate,
        holder: UUID?,
    ): HeldTill {
        val session =
            sessions.lockLive(organisationId, setOf(tillId)).singleOrNull()?.takeIf {
                it.status == TillSessionStatus.OPEN && it.businessDate == today
            } ?: conflict(PaymentErrors.SESSION_NOT_OPEN, "Nobody holds the vault today.")
        if (holder != null && session.tellerUserId != holder) {
            throw ForbiddenOperationException(
                code = PaymentErrors.SESSION_NOT_TELLER,
                safeDetail = "Only the person who holds the vault may move its cash.",
            )
        }
        return HeldTill(tills.lock(organisationId, setOf(tillId)).single(), session)
    }

    private fun transitAccount(
        organisationId: UUID,
        place: EndPlace,
    ): UUID? =
        mappingSets.accountOf(
            organisationId,
            mappingSetOf(organisationId, place),
            AccountRole.TRANSIT,
        )

    private fun invalidEnds(detail: String): Nothing =
        invalid(PaymentErrors.TRANSFER_INVALID, detail)
}
