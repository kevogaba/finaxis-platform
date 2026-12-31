package com.finaxis.platform.lending.application.product

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanQuote
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.QuoteRequest
import com.finaxis.platform.lending.domain.TermsProblem
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What the calculator is asked. */
data class LoanQuoteQuery(
    val versionId: UUID,
    val amount: BigDecimal,
    val instalments: Int,
    /** The day of the payout; null for the business date. */
    val startsOn: LocalDate?,
) {
    override fun toString(): String = "LoanQuoteQuery(versionId=$versionId)"
}

/** A quote and the currency of its amounts. */
data class LoanQuoteResult(
    val currencyCode: String,
    val quote: LoanQuote,
)

/**
 * The loan calculator (#607, ADR 0069 N6): what a loan under one version of a product's terms
 * would be. It stores nothing and says nothing of who may have such a loan.
 */
@Service
class LoanQuoteService(
    private val guard: LendingPermissionGuard,
    private val versions: LoanProductVersionStore,
    private val tenants: LendingTenantLookup,
) {
    /** The loan [query] asks for, under a version of any status. */
    @GatedRead
    @Transactional(readOnly = true)
    fun quote(
        actor: LendingActor,
        query: LoanQuoteQuery,
    ): LoanQuoteResult {
        val organisationId = actor.organisationId
        guard.requireTenantPermission(
            actor.actorId,
            organisationId,
            LendingPermissions.PRODUCT_VIEW,
        )
        val version =
            versions.find(organisationId, query.versionId) ?: throw ResourceNotFoundException()
        val today = tenants.requireBusinessDate(organisationId)
        val startsOn = query.startsOn ?: today
        if (startsOn < today || startsOn > today.plusYears(1)) {
            refuse(TermsProblem("The loan starts within a year of the business date.", "starts_on"))
        }
        val request = QuoteRequest(query.amount, query.instalments, startsOn)
        LoanQuotes.problemWith(version.terms, request, version.currencyCode)?.let(::refuse)
        val quote =
            LoanQuotes.of(version.terms, request, version.currencyCode)
                ?: refuse(
                    TermsProblem(
                        "The amount is too small for its charges or for so many instalments.",
                        "amount",
                    ),
                )
        return LoanQuoteResult(version.currencyCode, quote)
    }

    private fun refuse(problem: TermsProblem): Nothing =
        invalid(LoanProductErrors.QUOTE_INVALID, problem.detail, problem.field)
}
