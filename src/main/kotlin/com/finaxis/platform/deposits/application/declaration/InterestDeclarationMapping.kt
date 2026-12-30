package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.deposits.domain.InterestSource
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The mapping set that posts declared interest: the one of the product's terms in force. What a
 * declaration needs of it is asked when it is approved and paid, not of every product's terms,
 * because a society may never declare any.
 */
@Component
class InterestDeclarationMapping(
    private val versions: DepositProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val allocations: InterestAllocationStore,
) {
    /**
     * The set that posts [declaration] today, once it maps what that takes: interest payable to
     * its control account, and the reserve to the account that holds what [fund] set aside.
     */
    fun toPost(
        declaration: InterestDeclaration,
        fund: AppropriatedFund?,
        today: LocalDate,
    ): UUID {
        val set = setInForce(declaration, today)
        val (event, date) =
            when (declaration.year.source) {
                InterestSource.EXPENSE -> {
                    DepositPostingEvent.BOSA_INTEREST_ACCRUED to declaration.year.endDate
                }

                InterestSource.SURPLUS -> {
                    DepositPostingEvent.BOSA_INTEREST_APPROPRIATED to today
                }
            }
        requireCovers(declaration, set, setOf(event), date)
        requireControl(
            declaration,
            set,
            AccountRole.INTEREST_PAYABLE,
            ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE,
        )
        if (fund != null && !drawsOn(declaration, set, fund)) {
            conflict(
                InterestDeclarationErrors.ACCOUNT_MISMATCH,
                "The mapping set draws on another reserve than the appropriation filled.",
            )
        }
        return set
    }

    /**
     * The set that pays [declaration] by [routes] today, with [taxPercent] withheld, once it maps
     * what that takes and takes the money from the account the posting left it in.
     */
    fun toPay(
        declaration: InterestDeclaration,
        routes: Set<InterestRoute>,
        taxPercent: BigDecimal,
        today: LocalDate,
    ): UUID {
        val set = setInForce(declaration, today)
        val events =
            routes.mapNotNull(EVENTS::get).toSet() +
                setOf(DepositPostingEvent.BOSA_INTEREST_TAX).filter { taxPercent.signum() > 0 }
        requireCovers(declaration, set, events, today)
        requireSameAccount(declaration, set)
        if (InterestRoute.DEPOSITS in routes) {
            requireControl(
                declaration,
                set,
                AccountRole.MEMBER_DEPOSITS,
                ControlSubledgerKind.MEMBER_DEPOSITS,
            )
        }
        if (InterestRoute.SAVINGS in routes) {
            requireControl(
                declaration,
                set,
                AccountRole.SAVINGS_DEPOSITS,
                ControlSubledgerKind.SAVINGS_DEPOSITS,
            )
        }
        if (InterestRoute.CASH in routes) requireClearing(declaration, set, today)
        return set
    }

    /**
     * The set that posts [interim] interest of a member who leaves today, with [tax] withheld. The
     * payment into the account itself is judged where it is made.
     */
    fun toLeave(
        interim: InterestDeclaration,
        tax: BigDecimal,
        today: LocalDate,
    ): UUID {
        val set = setInForce(interim, today)
        val events =
            setOf(DepositPostingEvent.BOSA_INTEREST_ACCRUED) +
                setOf(DepositPostingEvent.BOSA_INTEREST_TAX).filter { tax.signum() > 0 }
        requireCovers(interim, set, events, today)
        requireControl(
            interim,
            set,
            AccountRole.INTEREST_PAYABLE,
            ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE,
        )
        return set
    }

    /** The set of the product's terms in force on [today]. */
    fun setInForce(
        declaration: InterestDeclaration,
        today: LocalDate,
    ): UUID =
        versions
            .inForce(
                FamilyScope(declaration.organisationId, declaration.product.family),
                declaration.product.id,
                today,
            )?.terms
            ?.mappingSetId
            ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )

    private fun drawsOn(
        declaration: InterestDeclaration,
        set: UUID,
        fund: AppropriatedFund,
    ): Boolean =
        mappingSets.accountOf(
            declaration.organisationId,
            set,
            AccountRole.DEPOSIT_INTEREST_RESERVE,
        ) == fund.glAccountId

    private fun requireSameAccount(
        declaration: InterestDeclaration,
        set: UUID,
    ) {
        val organisationId = declaration.organisationId
        val role = AccountRole.INTEREST_PAYABLE
        val journal = allocations.journals(declaration).firstOrNull() ?: return
        val filled = mappingSets.accountPosted(organisationId, journal.journalEntryId, role)
        if (mappingSets.accountOf(organisationId, set, role) != filled) {
            conflict(
                InterestDeclarationErrors.ACCOUNT_MISMATCH,
                "The mapping set pays from another account than the interest was posted to.",
            )
        }
    }

    private fun requireClearing(
        declaration: InterestDeclaration,
        set: UUID,
        today: LocalDate,
    ) {
        val clears =
            mappingSets.postsOnly(
                declaration.organisationId,
                ProductPosting(
                    DepositPostingEvent.BOSA_INTEREST_PAYOUT.name,
                    declaration.product.type.name,
                    set,
                    PostingSide.CREDIT,
                ),
                today,
                GlAccountDesignation.PAYOUTS_CLEARING,
            )
        if (!clears) {
            conflict(
                InterestDeclarationErrors.ACCOUNT_MISMATCH,
                "The mapping set must send payouts through the payouts clearing account.",
            )
        }
    }

    private fun requireCovers(
        declaration: InterestDeclaration,
        set: UUID,
        events: Set<DepositPostingEvent>,
        date: LocalDate,
    ) = mappingSets.requireCovers(
        organisationId = declaration.organisationId,
        mappingSetId = set,
        eventCodes = events.map { it.name }.toSet(),
        productClass = declaration.product.type.name,
        date = date,
    )

    private fun requireControl(
        declaration: InterestDeclaration,
        set: UUID,
        role: AccountRole,
        kind: ControlSubledgerKind,
    ) {
        if (!mappingSets.mapsControl(declaration.organisationId, set, role, kind)) {
            conflict(
                DepositProductErrors.CONTROL_ACCOUNT_WRONG,
                "The mapping set must map ${role.name} to the ${kind.name} control account.",
            )
        }
    }

    private companion object {
        /** What a payment by each route posts; what stays payable posts nothing. */
        val EVENTS =
            mapOf(
                InterestRoute.DEPOSITS to DepositPostingEvent.BOSA_INTEREST_PAID,
                InterestRoute.SAVINGS to DepositPostingEvent.BOSA_INTEREST_TO_SAVINGS,
                InterestRoute.CASH to DepositPostingEvent.BOSA_INTEREST_PAYOUT,
            )
    }
}
