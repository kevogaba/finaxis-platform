package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.accounting.FiscalYearState
import com.finaxis.platform.accounting.FiscalYears
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.DepositTermsChecks
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestDeclared
import com.finaxis.platform.deposits.domain.InterestSource
import com.finaxis.platform.deposits.domain.YearlyBasis
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The rate of one fiscal year, and the appropriation it draws on where the by-laws ask one. */
data class DeclareYearCommand(
    val productId: UUID,
    val ratePercent: BigDecimal,
    val fiscalYearId: UUID,
    val appropriationId: UUID?,
)

/** The rate for members who leave from [effectiveFrom] on. */
data class DeclareInterimCommand(
    val productId: UUID,
    val ratePercent: BigDecimal,
    val effectiveFrom: LocalDate,
)

/**
 * Declares the interest on deposits that earn a rate set once a year (#593, ADR 0068 N6, O2, O3).
 * The by-laws in force when the year ended say what it is worked out on and whether the year
 * bears it, before it closes, or the surplus does, once the general meeting has shared it out.
 *
 * Locks: the appropriation, the fiscal year's last period.
 */
@Service
@Transactional
@Suppress("LongParameterList") // What one declaration is checked against.
class InterestDeclarationService(
    private val guard: DepositPermissionGuard,
    private val auditService: AuditService,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val terms: DepositTermsChecks,
    private val declarations: InterestDeclarationStore,
    private val allocations: InterestAllocationStore,
    private val society: SocietyPolicy,
    private val years: FiscalYears,
    private val appropriated: AppropriatedFunds,
    private val tenants: DepositTenantLookup,
    private val events: TransitionEventPublisher,
) {
    /** Declares a year's rate and has the accounts' shares worked out in the background. */
    fun declareYear(
        actor: DepositActor,
        policy: FamilyPolicy,
        command: DeclareYearCommand,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_PREPARE,
        )
        requireRate(command.ratePercent)
        val (product, today) = declarable(actor, policy, command.productId)
        val fund = command.appropriationId?.let { claimed(actor.organisationId, it, product) }
        val year = yearOf(actor.organisationId, command.fiscalYearId, fund)
        if (!year.endDate.isBefore(today)) {
            conflict(InterestDeclarationErrors.YEAR_NOT_ENDED, "The fiscal year has not ended.")
        }
        val basis = basisOf(actor.organisationId, year, fund)
        if (allocations.openedAfter(
                actor.organisationId,
                product.id,
                basis.balanceDates(year.startDate, year.endDate).first(),
            )
        ) {
            conflict(
                InterestDeclarationErrors.YEAR_INCOMPLETE,
                "The accounts were brought in during the year, so its balances are not known.",
            )
        }
        val declared =
            insert(
                actor,
                policy,
                product.id,
                DeclaredTerms.Year(
                    ratePercent = command.ratePercent,
                    fiscalYearId = year.fiscalYearId,
                    startDate = year.startDate,
                    endDate = year.endDate,
                    basis = basis,
                    appropriationId = fund?.appropriationId,
                ),
            )
        events.publish(InterestDeclared(declared.organisationId, declared.id))
        return declared
    }

    /** Declares the rate of members who leave, which then awaits its approval. */
    fun declareInterim(
        actor: DepositActor,
        policy: FamilyPolicy,
        command: DeclareInterimCommand,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_PREPARE,
        )
        requireRate(command.ratePercent)
        val (product, _) = declarable(actor, policy, command.productId)
        terms.requireStartInWindow(actor.organisationId, command.effectiveFrom, lock = false)
        return insert(
            actor,
            policy,
            product.id,
            DeclaredTerms.Interim(command.ratePercent, command.effectiveFrom),
        )
    }

    private fun insert(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
        terms: DeclaredTerms,
    ): InterestDeclaration {
        val scope = FamilyScope(actor.organisationId, policy.family)
        val declared =
            declarations.insert(scope, productId, terms, actor.actorId)
                ?: conflict(
                    InterestDeclarationErrors.ALREADY_DECLARED,
                    "This interest is already declared; withdraw or decide that one first.",
                )
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_CREATE,
                actor.actorId,
                declared,
            ),
        )
        return declared
    }

    private fun declarable(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
    ): Pair<DepositProduct, LocalDate> {
        check(policy.declaresInterest) { "The family's interest is not declared." }
        val scope = FamilyScope(actor.organisationId, policy.family)
        val product =
            products.find(scope, productId)
                ?: invalid(
                    DepositAccountErrors.PRODUCT_UNKNOWN,
                    "No such deposit product in the organisation.",
                )
        val today =
            tenants.currentBusinessDate(actor.organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        versions.inForce(scope, productId, today)
            ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        return product to today
    }

    private fun claimed(
        organisationId: UUID,
        appropriationId: UUID,
        product: DepositProduct,
    ): AppropriatedFund =
        appropriated
            .claim(organisationId, appropriationId, AppropriationPurpose.DEPOSIT_INTEREST)
            ?.takeIf { it.currencyCode == product.currencyCode }
            ?: invalid(
                InterestDeclarationErrors.APPROPRIATION_INVALID,
                "The appropriation is not posted, or set nothing aside for this interest.",
            )

    private fun yearOf(
        organisationId: UUID,
        fiscalYearId: UUID,
        fund: AppropriatedFund?,
    ): FiscalYearState {
        val year = years.claim(organisationId, fiscalYearId)
        if (year == null || (fund != null && fund.yearEndDate != year.endDate)) {
            invalid(
                InterestDeclarationErrors.YEAR_INVALID,
                "The fiscal year is unknown, or is not the year the appropriation is of.",
            )
        }
        return year
    }

    /** What the by-laws of the year's last day say, once [fund] is what they ask for. */
    private fun basisOf(
        organisationId: UUID,
        year: FiscalYearState,
        fund: AppropriatedFund?,
    ): YearlyBasis {
        val bylaws = society.forTenant(organisationId, year.endDate)
        when (InterestSource.valueOf(bylaws.depositInterestSource)) {
            InterestSource.SURPLUS -> {
                if (fund == null) {
                    invalid(
                        InterestDeclarationErrors.APPROPRIATION_REQUIRED,
                        "The by-laws pay this interest out of the surplus; name the appropriation.",
                    )
                }
            }

            InterestSource.EXPENSE -> {
                if (fund != null) {
                    invalid(
                        InterestDeclarationErrors.APPROPRIATION_NOT_USED,
                        "The by-laws make this interest a cost of the year, not of the surplus.",
                    )
                }
                if (year.closed) {
                    conflict(
                        InterestDeclarationErrors.YEAR_CLOSED,
                        "The fiscal year is closed and can bear no more interest.",
                    )
                }
            }
        }
        return YearlyBasis.valueOf(bylaws.depositInterestBasis)
    }

    private fun requireRate(ratePercent: BigDecimal) {
        if (ratePercent.signum() < 0 ||
            ratePercent > MAX_RATE ||
            ratePercent.stripTrailingZeros().scale() > RATE_DECIMALS
        ) {
            invalid(
                InterestDeclarationErrors.RATE_INVALID,
                "The rate must be a percentage from 0 to 100 with at most four decimals.",
            )
        }
    }

    private companion object {
        const val RATE_DECIMALS = 4
        val MAX_RATE = BigDecimal(100)
    }
}
