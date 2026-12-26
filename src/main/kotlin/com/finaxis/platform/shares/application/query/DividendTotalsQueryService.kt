package com.finaxis.platform.shares.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendDeclarationStore
import com.finaxis.platform.shares.application.dividend.DividendPaid
import com.finaxis.platform.shares.application.dividend.DividendSum
import com.finaxis.platform.shares.application.dividend.DividendTotalsStore
import com.finaxis.platform.shares.application.statedOrNull
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.Currency
import java.util.UUID

/** What a dividend comes to for the members and the revenue authority. */
data class DividendTotals(
    val currencyCode: String,
    /** What the earning accounts earn before tax. */
    val gross: DividendSum,
    /** Null when the pack in force does not state it; the approval then refuses. */
    val taxPercent: BigDecimal?,
    /** Null with [taxPercent]. */
    val withholdingTax: BigDecimal?,
    /** Whether a part first pays the shares a member is behind with; null with no by-laws. */
    val deductsShareArrears: Boolean?,
    /** That part; null until the dividend is posted. */
    val arrearsToShares: BigDecimal?,
    /** What was paid out and what is owed; null until the dividend is posted. */
    val paid: DividendPaid?,
) {
    /** What the members receive, in money or shares: the gross less the tax. */
    val afterTax: BigDecimal? = withholdingTax?.let { gross.amount - it }

    /** What is left of [afterTax] once unpaid shares are paid. */
    val net: BigDecimal? = arrearsToShares?.let { afterTax?.minus(it) }
}

/**
 * What a dividend comes to, so that a person who approves it sees the tax and what the members
 * receive first. Until the approval fixes them, the tax rate and the arrears rule are those in
 * force on the business date.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class DividendTotalsQueryService(
    private val guard: SharePermissionGuard,
    private val declarations: DividendDeclarationStore,
    private val totals: DividendTotalsStore,
    private val regulations: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
    private val tenants: ShareTenantLookup,
) {
    /** The totals of the run that counts; another tenant's dividend is not found. */
    @GatedRead
    fun get(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendTotals {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            SharePermissions.DIVIDEND_VIEW,
        )
        val declaration =
            declarations.find(actor.organisationId, declarationId)
                ?: throw ResourceNotFoundException()
        val currency = checkNotNull(tenants.functionalCurrency(actor.organisationId))
        val taxPercent = taxPercent(declaration)
        val divided =
            totals.split(
                declaration,
                taxPercent ?: BigDecimal.ZERO,
                Currency.getInstance(currency).defaultFractionDigits,
            )
        val posted = declaration.status in POSTED
        return DividendTotals(
            currencyCode = currency,
            gross = divided.gross,
            taxPercent = taxPercent,
            withholdingTax = taxPercent?.let { divided.withholdingTax },
            deductsShareArrears = deductsShareArrears(declaration),
            arrearsToShares = divided.arrearsToShares.takeIf { posted },
            paid = if (posted) totals.paid(declaration) else null,
        )
    }

    private fun taxPercent(declaration: DividendDeclaration): BigDecimal? {
        declaration.decision.terms?.let { return it.taxPercent }
        val organisationId = declaration.organisationId
        val today = tenants.currentBusinessDate(organisationId) ?: return null
        return statedOrNull {
            regulations.forTenant(organisationId, today).shares.dividendWithholdingTaxPercent()
        }
    }

    private fun deductsShareArrears(declaration: DividendDeclaration): Boolean? {
        declaration.decision.terms?.let { return it.deductsShareArrears }
        val organisationId = declaration.organisationId
        val today = tenants.currentBusinessDate(organisationId) ?: return null
        return statedOrNull { bylaws.forTenant(organisationId, today).dividendDeductsShareArrears }
    }

    private companion object {
        val POSTED = setOf(DividendDeclarationStatus.POSTED, DividendDeclarationStatus.REVERSED)
    }
}
