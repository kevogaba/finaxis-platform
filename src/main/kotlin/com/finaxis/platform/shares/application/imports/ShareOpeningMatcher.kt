package com.finaxis.platform.shares.application.imports

import com.finaxis.platform.member.AdmittedMember
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.domain.ShareAmounts
import com.finaxis.platform.shares.domain.ShareOpeningCsv
import com.finaxis.platform.shares.domain.ShareOpeningRow
import com.finaxis.platform.shares.domain.ShareRowProblem
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A row whose member and product are known. */
data class MatchedRow(
    val source: ShareOpeningRow,
    val member: AdmittedMember,
    val product: ShareProduct,
) {
    /** The member and product, of whom there is one account. */
    val key: Pair<UUID, UUID> get() = member.memberId to product.id
}

/** Finds the member and the product each row of a file of opening shares names (#563). */
@Component
class ShareOpeningMatcher(
    private val members: AdmittedMembers,
    private val products: ShareProductStore,
) {
    /** The rows without a problem; each other row adds its first problem to [problems]. */
    fun match(
        organisationId: UUID,
        rows: List<ShareOpeningRow>,
        openingDate: LocalDate,
        problems: MutableList<ShareRowProblem>,
    ): List<MatchedRow> {
        val named = members.findByNumber(organisationId, rows.map { it.memberNumber }.toSet())
        val offered = products.findByCode(organisationId, rows.map { it.productCode }.toSet())
        val seen = HashSet<Pair<UUID, UUID>>()
        return rows.mapNotNull { row ->
            val member = named[row.memberNumber]
            val product = offered[row.productCode]
            val match =
                if (member == null ||
                    product == null
                ) {
                    null
                } else {
                    MatchedRow(row, member, product)
                }
            val problem =
                when {
                    match != null -> problemOf(match, openingDate, seen)
                    member == null -> MEMBER_UNKNOWN
                    else -> PRODUCT_UNKNOWN
                }
            if (problem != null) problems += ShareRowProblem(row.row, problem)
            match?.takeIf { problem == null }
        }
    }

    private fun problemOf(
        match: MatchedRow,
        openingDate: LocalDate,
        seen: MutableSet<Pair<UUID, UUID>>,
    ): String? =
        when {
            !ShareAmounts.fits(match.source.amount, match.product.currencyCode) -> {
                ShareOpeningCsv.AMOUNT_INVALID
            }

            match.source.firstPaidOn?.isAfter(openingDate) == true -> {
                PAID_AFTER_OPENING
            }

            !seen.add(match.key) -> {
                ROW_REPEATED
            }

            else -> {
                null
            }
        }

    /** What a row may break beyond its form ([ShareOpeningCsv]). */
    companion object {
        /** No admitted member who is not leaving has the number. */
        const val MEMBER_UNKNOWN = "member_unknown"
        const val PRODUCT_UNKNOWN = "product_unknown"
        const val PAID_AFTER_OPENING = "first_paid_after_opening"

        /** The member and product stand in an earlier row. */
        const val ROW_REPEATED = "row_repeated"
    }
}
