package com.finaxis.platform.deposits.application

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.account.ContributionPlan
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountRequest
import com.finaxis.platform.deposits.application.account.DepositHold
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.account.SavingsWithdrawal
import com.finaxis.platform.deposits.application.charge.MonthCharge
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.instruction.StandingInstruction
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.leaving.DepositOffset
import com.finaxis.platform.deposits.application.leaving.DepositRefund
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.DepositTerm
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCase
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositFamily
import java.util.UUID

/**
 * The one place the deposits module builds an audit command, so no row holds an amount or typed
 * text (ADR 0007): there is no `reason`, `before` or `after`, and the facts are ids, enumeration
 * names, dates and counts. `DepositAuditFreeTextRuleTests` makes this the only way in.
 */
@Suppress("TooManyFunctions") // One builder for each act.
object DepositAuditCommands {
    /** The creation of [product]. */
    fun productCreated(
        actorId: UUID,
        product: DepositProduct,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = product.organisationId.toString(),
            action = DepositAuditActions.PRODUCT_CREATE,
            resourceType = "DEPOSIT_PRODUCT",
            resourceId = product.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            metadata =
                mapOf(
                    "family" to product.family.name,
                    "productType" to product.type.name,
                ),
        )

    /**
     * An act on [version]. It succeeded unless [refusalCode] says why not; it is marked when the
     * proposer approved it themselves (N13). A rejection's reason is never a fact.
     */
    fun version(
        action: String,
        actorId: UUID,
        version: DepositProductVersion,
        selfApproved: Boolean = false,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = version.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_PRODUCT_VERSION",
            resourceId = version.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("family", version.family.name)
                    put("depositProductId", version.depositProductId.toString())
                    put("versionNumber", version.versionNumber)
                    put("status", version.status.name)
                    put("effectiveFrom", version.terms.effectiveFrom.toString())
                    if (selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** An act on [account] itself; what was stated about it is not a fact. */
    fun account(
        action: String,
        actorId: UUID,
        account: DepositAccount,
    ): AuditCommand = aboutAccount(action, actorId, account)

    /** What a member agreed to pay each month from the start of [plan] on, without the amount. */
    fun plan(
        actorId: UUID,
        account: DepositAccount,
        plan: ContributionPlan,
    ): AuditCommand =
        aboutAccount(
            DepositAuditActions.ACCOUNT_PLAN,
            actorId,
            account,
            mapOf("effectiveFrom" to plan.effectiveFrom.toString()),
        )

    /**
     * A [movement] of [account]; it says what moved and when, never how much. [signedBy] are the
     * members who signed for a joint, group or company member.
     */
    fun moved(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        movement: DepositMovement,
        signedBy: Set<UUID> = emptySet(),
    ): AuditCommand =
        AuditCommand(
            actorType = actorType(actorId),
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_MOVEMENT",
            resourceId = movement.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            branchId = account.branchId.toString(),
            metadata =
                buildMap {
                    put("family", account.family.name)
                    put("depositAccountId", account.id.toString())
                    put("memberId", account.memberId.toString())
                    put("movementType", movement.type.name)
                    put("valueDate", movement.valueDate.toString())
                    put("journalEntryId", movement.journalEntryId.toString())
                    if (signedBy.isNotEmpty()) {
                        put("signedBy", signedBy.sorted().joinToString(","))
                    }
                },
        )

    /** An act on the notice [withdrawal] of [account]; never how much. */
    fun notice(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        withdrawal: SavingsWithdrawal,
    ): AuditCommand =
        aboutAccount(
            action,
            actorId,
            account,
            mapOf(
                "savingsWithdrawalId" to withdrawal.id.toString(),
                "availableOn" to withdrawal.notice?.availableOn.toString(),
            ),
        )

    /** An act on the [term] of [account]; never its amount, its rate or what it gave up. */
    fun term(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        term: DepositTerm,
    ): AuditCommand =
        aboutAccount(
            action,
            actorId,
            account,
            buildMap {
                put("depositTermId", term.id.toString())
                put("status", term.status.name)
                put("placedOn", term.placedOn.toString())
                term.maturity?.let { put("instruction", it.instruction.name) }
                term.maturesOn?.let { put("maturesOn", it.toString()) }
                term.endedOn?.let { put("endedOn", it.toString()) }
            },
        )

    /** An act of a lender on the pledge [hold] of [account]; never how much. */
    fun hold(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        hold: DepositHold,
    ): AuditCommand =
        aboutAccount(
            action,
            actorId,
            account,
            mapOf(
                "depositHoldId" to hold.id.toString(),
                "holdKind" to hold.kind.name,
            ),
        )

    /**
     * An act on [request]. It succeeded unless [refusalCode] says why not; it is marked when the
     * person who asked also approved (N13).
     */
    fun request(
        action: String,
        actorId: UUID,
        request: DepositAccountRequest,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = request.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_ACCOUNT_REQUEST",
            resourceId = request.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = request.branchId.toString(),
            metadata =
                buildMap {
                    put("depositAccountId", request.depositAccountId.toString())
                    put("kind", request.kind.name)
                    put("status", request.status.name)
                    request.holdId?.let { put("depositHoldId", it.toString()) }
                    if (request.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** What [lines] accounts held was stated for the draft [batchId]. */
    fun openingStated(
        actorId: UUID,
        scope: FamilyScope,
        batchId: UUID,
        lines: Int,
    ): AuditCommand =
        aboutOpening(
            DepositAuditActions.OPENING_STATE,
            actorId,
            scope,
            batchId,
            mapOf("lines" to lines),
        )

    /** An opening batch that opened [accounts] accounts, or took back what they held. */
    fun opening(
        action: String,
        family: DepositFamily,
        posting: OpeningDetailPosting,
        accounts: Int,
    ): AuditCommand =
        aboutOpening(
            action,
            posting.actorId,
            FamilyScope(posting.organisationId, family),
            posting.batchId,
            mapOf("accounts" to accounts, "valueDate" to posting.openingDate.toString()),
        )

    /** Interest paid after [run] to [accounts] accounts, for all that waited; never how much. */
    fun interestPaid(
        run: InterestRun,
        accounts: Int,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_SYSTEM,
            actorId = SystemActor.ID.toString(),
            tenantId = run.scope.organisationId.toString(),
            action = DepositAuditActions.INTEREST_PAY,
            resourceType = "INTEREST_ACCRUAL_RUN",
            resourceId = run.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = run.scope.branchId.toString(),
            metadata =
                mapOf(
                    "family" to run.scope.family.name,
                    "depositProductId" to run.scope.productId.toString(),
                    "valueDate" to run.accruedOn.toString(),
                    "accounts" to accounts,
                ),
        )

    /** A month's [charge] taken from [accounts] accounts; never how much. */
    fun monthCharged(
        charge: MonthCharge,
        accounts: Int,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_SYSTEM,
            actorId = SystemActor.ID.toString(),
            tenantId = charge.scope.organisationId.toString(),
            action = DepositAuditActions.CHARGE_MONTH,
            resourceType = "DEPOSIT_PRODUCT",
            resourceId = charge.scope.productId.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = charge.scope.branchId.toString(),
            metadata =
                mapOf(
                    "family" to charge.scope.family.name,
                    "kind" to charge.kind.name,
                    "month" to charge.month.toString(),
                    "accounts" to accounts,
                ),
        )

    /** An act on the standing [instruction] of [account]; never its amount. */
    fun instruction(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        instruction: StandingInstruction,
    ): AuditCommand =
        aboutAccount(
            action,
            actorId,
            account,
            buildMap {
                put("standingInstructionId", instruction.id.toString())
                put("kind", instruction.terms.kind.name)
                put("targetType", instruction.terms.target.type.name)
                put("status", instruction.status.name)
                instruction.nextRunOn?.let { put("nextRunOn", it.toString()) }
            },
        )

    /**
     * An act on [declaration], without its rate or what it comes to. It succeeded unless
     * [refusalCode] says why not.
     */
    fun declaration(
        action: String,
        actorId: UUID,
        declaration: InterestDeclaration,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = declaration.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_INTEREST_DECLARATION",
            resourceId = declaration.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("depositProductId", declaration.product.id.toString())
                    put("kind", declaration.terms.kind.name)
                    put("status", declaration.status.name)
                    if (declaration.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /**
     * An act on the unclaimed asset [case], without its amount, its reference or why it was sent
     * back. It succeeded unless [refusalCode] says why not.
     */
    fun unclaimed(
        action: String,
        actorId: UUID,
        case: UnclaimedCase,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = actorType(actorId),
            actorId = actorId.toString(),
            tenantId = case.organisationId.toString(),
            action = action,
            resourceType = "UNCLAIMED_ASSET_CASE",
            resourceId = case.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = case.branchId.toString(),
            metadata =
                buildMap {
                    put("depositAccountId", case.depositAccountId.toString())
                    put("assetClass", case.assetClass.name)
                    put("destination", case.rule.destination.name)
                    put("status", case.status.name)
                    put("presumedOn", case.presumedOn.toString())
                    case.notice?.let { put("noticeEndsOn", it.endsOn.toString()) }
                    if (case.settlement?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** The end of [account] because its member left by the exit [exitId]. */
    fun accountClosed(
        actorId: UUID,
        account: DepositAccount,
        exitId: UUID,
    ): AuditCommand =
        aboutAccount(
            DepositAuditActions.ACCOUNT_CLOSE,
            actorId,
            account,
            mapOf("memberExitId" to exitId.toString()),
        )

    /** An act on [refund], what somebody gets when a member left; its amount is no fact. */
    fun refund(
        action: String,
        actorId: UUID,
        refund: DepositRefund,
    ): AuditCommand =
        AuditCommand(
            actorType = actorType(actorId),
            actorId = actorId.toString(),
            tenantId = refund.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_REFUND",
            resourceId = refund.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            branchId = refund.branchId.toString(),
            metadata =
                buildMap {
                    put("family", refund.family.name)
                    put("depositAccountId", refund.depositAccountId.toString())
                    put("memberId", refund.memberId.toString())
                    put("memberExitId", refund.memberExitId.toString())
                    put("status", refund.status.name)
                    put("attempt", refund.attempt)
                    refund.nomineeId?.let { put("nomineeId", it.toString()) }
                },
        )

    /**
     * An act on [offset], which pays a loan. It succeeded unless [refusalCode] says why not; the
     * loan, the amount and the reasons are no facts.
     */
    fun offset(
        action: String,
        actorId: UUID,
        offset: DepositOffset,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = actorType(actorId),
            actorId = actorId.toString(),
            tenantId = offset.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_OFFSET",
            resourceId = offset.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = offset.branchId.toString(),
            metadata =
                buildMap {
                    put("family", offset.family.name)
                    put("depositAccountId", offset.depositAccountId.toString())
                    put("memberId", offset.memberId.toString())
                    put("status", offset.status.name)
                    put("noticeGivenOn", offset.noticeGivenOn.toString())
                    put("requestedBy", offset.requestedBy.toString())
                    offset.decision?.let { put("decidedBy", it.by.toString()) }
                    if (offset.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    private fun aboutOpening(
        action: String,
        actorId: UUID,
        scope: FamilyScope,
        batchId: UUID,
        facts: Map<String, Any>,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = scope.organisationId.toString(),
            action = action,
            resourceType = "OPENING_BALANCE_BATCH",
            resourceId = batchId.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            metadata = mapOf("family" to scope.family.name) + facts,
        )

    private fun aboutAccount(
        action: String,
        actorId: UUID,
        account: DepositAccount,
        facts: Map<String, Any> = emptyMap(),
    ): AuditCommand =
        AuditCommand(
            actorType = actorType(actorId),
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_ACCOUNT",
            resourceId = account.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = account.branchId.toString(),
            metadata =
                mapOf(
                    "family" to account.family.name,
                    "memberId" to account.memberId.toString(),
                    "depositProductId" to account.depositProductId.toString(),
                ) + facts,
        )

    /** What a term does when it ends is nobody's act of the day. */
    private fun actorType(actorId: UUID) =
        if (actorId == SystemActor.ID) ACTOR_TYPE_SYSTEM else ACTOR_TYPE_USER

    private const val ACTOR_TYPE_USER = "USER"
    private const val ACTOR_TYPE_SYSTEM = "SYSTEM"
}
