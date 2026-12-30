package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InterestSource
import com.finaxis.platform.deposits.domain.YearlyBasis
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The product a rate is declared for. */
data class DeclaredProduct(
    val id: UUID,
    val family: DepositFamily,
    val type: DepositProductType,
    val code: String,
    val currencyCode: String,
)

/** What a declaration states; it never changes. */
sealed class DeclaredTerms(
    /** Which kind of declaration these are the terms of. */
    val kind: DeclarationKind,
) {
    /** The yearly rate in percent. */
    abstract val ratePercent: BigDecimal

    /** The rate of one fiscal year. */
    data class Year(
        override val ratePercent: BigDecimal,
        val fiscalYearId: UUID,
        val startDate: LocalDate,
        val endDate: LocalDate,
        val basis: YearlyBasis,
        /** The appropriation it draws on; null when the year itself bears it. */
        val appropriationId: UUID?,
    ) : DeclaredTerms(DeclarationKind.YEAR) {
        /** Where the money comes from. */
        val source: InterestSource
            get() =
                if (appropriationId == null) InterestSource.EXPENSE else InterestSource.SURPLUS
    }

    /** The rate for members who leave from [effectiveFrom] on. */
    data class Interim(
        override val ratePercent: BigDecimal,
        val effectiveFrom: LocalDate,
    ) : DeclaredTerms(DeclarationKind.INTERIM)
}

/** The tax a payment withholds and the pack version that states it. */
data class InterestTax(
    val percent: BigDecimal,
    val packVersionId: UUID,
)

/** Who ended the wait of a declaration, when, and why if they refused it. */
data class DeclarationDecision(
    val by: UUID,
    val at: Instant,
    val reason: String?,
    /** Whether the person who declared it approved it too (N13). */
    val selfApproved: Boolean,
) {
    override fun toString(): String = "DeclarationDecision(by=$by)"
}

/** Who took a declaration back, when, on which business date and why. */
data class DeclarationReversal(
    val by: UUID,
    val at: Instant,
    val on: LocalDate,
    val reason: String,
) {
    override fun toString(): String = "DeclarationReversal(by=$by)"
}

/** The interest declared on one product (`V131`, `rebate_declaration`). */
data class InterestDeclaration(
    val id: UUID,
    val organisationId: UUID,
    val product: DeclaredProduct,
    val terms: DeclaredTerms,
    val status: DeclarationStatus,
    /** What all accounts get before tax; null until it is worked out, and for an interim rate. */
    val totalGross: BigDecimal?,
    val meetingDocumentId: UUID?,
    /** Set with the first payment. */
    val tax: InterestTax?,
    val declaredBy: UUID,
    val declaredAt: Instant,
    val decision: DeclarationDecision?,
    val reversal: DeclarationReversal?,
) {
    /** The year's terms of a declaration that is known to be of a year. */
    val year: DeclaredTerms.Year
        get() = terms as DeclaredTerms.Year

    override fun toString(): String = "InterestDeclaration(id=$id, status=$status)"
}
