package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.member.RegisteredMember
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What one account held when the society moved to Finaxis. */
data class AccountOpeningBalance(
    val memberId: UUID,
    val depositProductId: UUID,
    val amount: BigDecimal,
    /** The account's old number, where a member may have several of the product. */
    val lineReference: String? = null,
    /** What the member agreed to pay each month, where members are asked to. */
    val monthlyAmount: BigDecimal? = null,
    val lastActivityOn: LocalDate? = null,
    /** What the old books owed the account in interest, up to and with the opening date. */
    val accruedInterest: BigDecimal? = null,
    /** The term a fixed or call deposit is in. */
    val term: OpeningTerm? = null,
) {
    /** Whether the line takes the account out of the detail. */
    internal val removes: Boolean get() = amount.signum() == 0

    internal val key get() = OpeningLineKey(depositProductId, memberId, lineReference)

    override fun toString(): String = "AccountOpeningBalance(memberId=$memberId)"
}

/**
 * The detail of a draft opening batch for one family (#591, ADR 0068 N14). It is accounting's
 * draft, so accounting says who may change and read it, and when. No account is opened until the
 * batch is approved.
 */
@Service
class DepositOpeningService(
    private val drafts: OpeningBatchDrafts,
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val openings: DepositOpeningStore,
    private val auditService: AuditService,
) {
    /**
     * States what the accounts of [lines] held, for [batchId], and returns what the family's whole
     * detail then totals. An account stated before is replaced, an amount of zero takes it out, and
     * every other stays, so a large society states its accounts in parts.
     *
     * All or nothing: a refusal names the first line at fault. The terms of a product may start
     * later than the opening, so none need be in force, but for a fixed or call deposit: its term
     * is held under those in force or, failing them, those approved.
     */
    @Transactional
    fun state(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
        lines: List<AccountOpeningBalance>,
    ): List<DepositOpeningTotal> {
        val scope = FamilyScope(actor.organisationId, policy.family)
        val openingDate =
            drafts.lockOwnDraft(
                AccountingContext(actor.organisationId, null, actor.actorId),
                batchId,
            )
        val offered =
            lines
                .map { it.depositProductId }
                .distinct()
                .mapNotNull { products.find(scope, it) }
                .associateBy { it.id }
        requireValid(policy, lines, offered, openingDate)
        val termVersions = termVersions(scope, lines, openingDate)
        val memberIds = lines.map { it.memberId }.toSet()
        val staying = members.lockStaying(actor.organisationId, memberIds)
        val existing =
            if (policy.oneAccountEach) {
                openings.accountsOf(scope, memberIds).associateBy {
                    it.memberId to it.depositProductId
                }
            } else {
                emptyMap()
            }
        val stored =
            lines.mapIndexedNotNull { index, line ->
                if (line.removes) return@mapIndexedNotNull null
                val member = staying[line.memberId]
                refuseUnless(index, DepositAccountErrors.MEMBER_NOT_ELIGIBLE, member != null) {
                    "Only an admitted member who is not leaving has an account to open."
                }
                val account = existing[line.memberId to line.depositProductId]
                refuseUnless(
                    index,
                    DepositAccountErrors.ACCOUNT_CLOSED,
                    account?.status != DepositAccountStatus.CLOSED,
                ) { "The member's account of this product is closed." }
                checkNotNull(member)
                val version = termVersions[line.depositProductId]
                refuseUnless(
                    index,
                    DepositAccountErrors.OPENING_TERM_INVALID,
                    line.term == null || version != null,
                ) { "The product has no approved terms to hold the deposit under." }
                line.toStore(
                    numberStem = policy.numberOf(member, offered.getValue(line.depositProductId)),
                    // An account stays in the branch it was opened in.
                    branchId = account?.branchId ?: member.homeBranchId,
                    termVersionId = version?.takeIf { line.term != null },
                )
            }
        openings.putLines(scope, batchId, lines.map { it.key }, stored, actor.actorId)
        auditService.record(
            DepositAuditCommands.openingStated(actor.actorId, scope, batchId, lines.size),
        )
        return openings.totals(scope, batchId)
    }

    /** A page of the family's detail of [batchId], for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StatedDepositOpening> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        return openings.page(scope, batchId, page, size)
    }

    /** What the family's whole detail of [batchId] totals, for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun totals(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
    ): List<DepositOpeningTotal> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        return openings.totals(FamilyScope(actor.organisationId, policy.family), batchId)
    }

    /** The version of each product with a term in [lines] that the term is held under. */
    private fun termVersions(
        scope: FamilyScope,
        lines: List<AccountOpeningBalance>,
        openingDate: LocalDate,
    ): Map<UUID, UUID> =
        lines
            .filter { it.term != null }
            .map { it.depositProductId }
            .distinct()
            .mapNotNull {
                versions.inForce(scope, it, openingDate)
                    ?: versions.approved(scope, it, forUpdate = false)
            }.associate { it.depositProductId to it.id }

    private fun AccountOpeningBalance.toStore(
        numberStem: String,
        branchId: UUID,
        termVersionId: UUID?,
    ) = NewOpeningLine(
        memberId = memberId,
        depositProductId = depositProductId,
        branchId = branchId,
        numberStem = numberStem,
        lineReference = lineReference,
        amount = amount,
        monthlyAmount = monthlyAmount,
        lastActivityOn = lastActivityOn,
        accruedInterest = accruedInterest?.takeIf { it.signum() > 0 },
        term = term,
        termVersionId = termVersionId,
    )

    private fun requireValid(
        policy: FamilyPolicy,
        lines: List<AccountOpeningBalance>,
        offered: Map<UUID, DepositProduct>,
        openingDate: LocalDate,
    ) {
        val seen = HashSet<Any>()
        lines.forEachIndexed { index, line ->
            val product = offered[line.depositProductId]
            refuseUnless(index, DepositAccountErrors.PRODUCT_UNKNOWN, product != null) {
                "No product of this family has this id."
            }
            checkNotNull(product)
            refuseUnless(
                index,
                DepositAccountErrors.OPENING_TERM_INVALID,
                line.removes || line.termFits(product.type, openingDate),
            ) {
                "A fixed deposit states its rate, the days it was placed and ends, around the " +
                    "opening date, and that it is placed again; a call deposit its rate and the " +
                    "day it was placed; any other account no term."
            }
            refuseUnless(
                index,
                DepositAccountErrors.OPENING_LINE_INVALID,
                line.fits(policy, product),
            ) {
                "Savings name the account's old number; member deposits have no old number, " +
                    "last use or earned interest, and alone may have a monthly amount."
            }
            refuseUnless(
                index,
                DepositAccountErrors.OPENING_LINE_REPEATED,
                seen.add(
                    line.depositProductId to (line.lineReference ?: line.memberId),
                ),
            ) { "The account already has a line." }
            refuseUnless(
                index,
                DepositAccountErrors.AMOUNT_INVALID,
                line.amounts().all {
                    DepositAmounts.fits(it, product.currencyCode)
                },
            ) { "An amount must not be negative and must fit the currency." }
            refuseUnless(
                index,
                DepositAccountErrors.OPENING_LAST_USE_INVALID,
                line.lastActivityOn?.isAfter(openingDate) != true,
            ) { "The last use is not after the opening date." }
        }
    }

    private fun AccountOpeningBalance.amounts() =
        listOfNotNull(amount, monthlyAmount, accruedInterest)

    private fun AccountOpeningBalance.fits(
        policy: FamilyPolicy,
        product: DepositProduct,
    ): Boolean =
        (lineReference == null) == policy.oneAccountEach &&
            (monthlyAmount == null || policy.askedMonthly) &&
            (accruedInterest == null || product.type in policy.accruingTypes) &&
            (lastActivityOn == null || !policy.oneAccountEach)

    private fun AccountOpeningBalance.termFits(
        type: DepositProductType,
        openingDate: LocalDate,
    ): Boolean {
        if (term == null) return type !in TERM_TYPES
        val fixed = type == DepositProductType.FIXED
        return type in TERM_TYPES &&
            (term.maturesOn != null) == fixed &&
            (term.instruction?.rolls == true) == fixed &&
            term.ratePercent in BigDecimal.ZERO..HUNDRED &&
            !term.placedOn.isAfter(openingDate) &&
            term.maturesOn?.isAfter(openingDate) != false
    }

    private fun FamilyPolicy.numberOf(
        member: RegisteredMember,
        product: DepositProduct,
    ) = "$numberPrefix${member.memberNumber}-${product.code}"

    private inline fun refuseUnless(
        index: Int,
        code: String,
        accepted: Boolean,
        detail: () -> String,
    ) {
        if (!accepted) throw InvalidOperationException(code, detail(), field = "lines[$index]")
    }

    private companion object {
        val HUNDRED = BigDecimal(100)
    }
}
