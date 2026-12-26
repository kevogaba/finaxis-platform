package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareAmounts
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a member had paid for one share product when the society moved to Finaxis. */
data class MemberOpening(
    val memberId: UUID,
    val shareProductId: UUID,
    val amount: BigDecimal,
    val firstPaidOn: LocalDate? = null,
) {
    /** Whether the line takes the member out of the detail. */
    internal val removes: Boolean get() = amount.signum() == 0

    override fun toString(): String = "MemberOpening(memberId=$memberId)"
}

/**
 * The per-member detail of a draft opening batch (#557, ADR 0064 S7). It is accounting's draft, so
 * accounting says who may change and read it, and when.
 */
@Service
class ShareOpeningService(
    private val drafts: OpeningBatchDrafts,
    private val members: ShareMembers,
    private val products: ShareProductStore,
    private val positions: SharePositionStore,
    private val openings: ShareOpeningStore,
    private val auditService: AuditService,
) {
    /**
     * States what the members of [lines] had paid, for [batchId], and returns what its whole detail
     * then totals. A member stated before is replaced, an amount of zero takes them out, and
     * everyone else stays, so a large society states its members in parts. It opens an empty
     * account, dated the opening date, for each member who has none.
     *
     * All or nothing: a refusal names the first line at fault. The terms of a product may start
     * later than the opening, so none need be in force, and a holding above the ownership cap is
     * history, not a new breach (S2).
     */
    @Transactional
    fun state(
        actor: ShareActor,
        batchId: UUID,
        lines: List<MemberOpening>,
    ): List<ShareOpeningTotal> {
        val organisation = actor.organisationId
        val openingDate =
            drafts.lockOwnDraft(AccountingContext(organisation, null, actor.actorId), batchId)
        val offered =
            lines
                .map { it.shareProductId }
                .distinct()
                .mapNotNull { products.find(organisation, it) }
                .associateBy { it.id }
        requireValid(lines, offered, openingDate)
        val held = members.lockStaying(organisation, lines.map { it.memberId }.toSet())
        lines.forEachIndexed { index, line ->
            refuseUnless(
                index,
                ShareAccountErrors.MEMBER_NOT_ELIGIBLE,
                line.removes || line.memberId in held,
            ) {
                "Only an admitted member who is not leaving has shares to open."
            }
        }
        offered.values.map { it.currencyCode }.toSortedSet().forEach {
            positions.lockTotal(organisation, it, actor.actorId)
        }
        val accounts = lockAccounts(organisation, lines)
        val stored =
            lines.mapIndexedNotNull { index, line ->
                val product = offered.getValue(line.shareProductId)
                val account =
                    accounts[line.memberId to product.id]
                        ?: if (line.removes) {
                            return@mapIndexedNotNull null
                        } else {
                            open(
                                actor,
                                product,
                                line.memberId,
                                held.getValue(line.memberId),
                                openingDate,
                            )
                        }
                refuseUnless(
                    index,
                    ShareAccountErrors.ACCOUNT_CLOSED,
                    line.removes || account.status == ShareAccountStatus.OPEN,
                ) {
                    "The share account is closed."
                }
                ShareOpeningLine(account.id, line.amount, line.firstPaidOn)
            }
        openings.putLines(organisation, batchId, stored, actor.actorId)
        auditService.record(
            ShareAuditCommands.openingStated(actor.actorId, organisation, batchId, lines.size),
        )
        return openings.totals(organisation, batchId)
    }

    /** A page of the detail of [batchId], by account number, for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(
        actor: ShareActor,
        batchId: UUID,
        page: Int,
        size: Int,
    ): SharePage<StatedShareOpening> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        requireValidPage(page, size)
        return openings.page(actor.organisationId, batchId, page, size)
    }

    /** What the whole detail of [batchId] totals by branch, for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun totals(
        actor: ShareActor,
        batchId: UUID,
    ): List<ShareOpeningTotal> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        return openings.totals(actor.organisationId, batchId)
    }

    /** The accounts the members of [lines] already have, by member and product. */
    private fun lockAccounts(
        organisationId: UUID,
        lines: List<MemberOpening>,
    ): Map<Pair<UUID, UUID>, ShareAccount> =
        lines
            .groupBy({ it.shareProductId }, { it.memberId })
            .toSortedMap()
            .flatMap { (product, ids) ->
                positions.lockAccountsOf(organisationId, product, ids.toSet())
            }.associateBy { it.memberId to it.shareProductId }

    private fun open(
        actor: ShareActor,
        product: ShareProduct,
        memberId: UUID,
        member: RegisteredMember,
        openingDate: LocalDate,
    ): ShareAccount =
        positions.open(
            NewShareAccount(
                organisationId = actor.organisationId,
                memberId = memberId,
                shareProductId = product.id,
                registered = member,
                productCode = product.code,
                openedOn = openingDate,
                openedBy = actor.actorId,
            ),
        )

    private fun requireValid(
        lines: List<MemberOpening>,
        offered: Map<UUID, ShareProduct>,
        openingDate: LocalDate,
    ) {
        val seen = HashSet<Pair<UUID, UUID>>()
        lines.forEachIndexed { index, line ->
            val product = offered[line.shareProductId]
            refuseUnless(index, ShareAccountErrors.OPENING_PRODUCT_UNKNOWN, product != null) {
                "No share product has this id."
            }
            refuseUnless(
                index,
                ShareAccountErrors.OPENING_LINE_REPEATED,
                seen.add(line.memberId to line.shareProductId),
            ) { "The member already has a line for this product." }
            refuseUnless(
                index,
                ShareAccountErrors.AMOUNT_INVALID,
                line.amount.signum() >= 0 &&
                    product != null &&
                    ShareAmounts.fits(line.amount, product.currencyCode),
            ) { "The amount must not be negative and must fit the currency." }
            refuseUnless(
                index,
                ShareAccountErrors.OPENING_FIRST_PAYMENT_INVALID,
                line.firstPaidOn?.isAfter(openingDate) != true,
            ) { "The first payment is not after the opening date." }
        }
    }

    private inline fun refuseUnless(
        index: Int,
        code: String,
        accepted: Boolean,
        detail: () -> String,
    ) {
        if (!accepted) throw InvalidOperationException(code, detail(), field = "lines[$index]")
    }
}
