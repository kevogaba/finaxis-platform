package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.domain.CheckoffMatch
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffVariance
import com.finaxis.platform.payments.domain.StatementFinding
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** An employer's file to keep; [contentDigest] is its SHA-256 in hexadecimal. */
data class NewCheckoffRemittance(
    val fileProfileId: UUID,
    val storedObjectId: UUID,
    val contentDigest: String,
)

/** What a file that was read comes to. */
data class RemittedTotal(
    /** The people it names. */
    val lineCount: Int,
    val amount: BigDecimal,
)

/** The employer's payment a file explains, and what of the file it does not cover. */
data class RemittancePayment(
    val receiptId: UUID,
    val unpaidCount: Int,
    val unpaidAmount: BigDecimal,
)

/** Who did something, and when. */
data class RemittanceAct(
    val by: UUID,
    val at: Instant,
)

/** A stored remittance (`V123`). [toString] shows no amount. */
data class CheckoffRemittance(
    val id: UUID,
    val organisationId: UUID,
    val cycleId: UUID,
    val fileProfileId: UUID,
    val storedObjectId: UUID,
    val status: CheckoffRemittanceStatus,
    val findings: List<StatementFinding>,
    val total: RemittedTotal?,
    val payment: RemittancePayment?,
    /** Who said who stays unpaid; null while everyone is paid. */
    val proposal: RemittanceAct?,
    val decision: RemittanceAct?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val creditedAt: Instant?,
    val uploadedBy: UUID?,
    val uploadedAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "CheckoffRemittance(id=$id, status=$status)"
}

/** One person of a remittance. [toString] shows nobody and no amount. */
data class CheckoffRemittanceLine(
    val id: UUID,
    /** Null for somebody the file leaves out. */
    val lineNumber: Int?,
    val memberId: UUID?,
    /** What the file calls somebody nobody knows, until it is erased. */
    val payrollNumber: String?,
    val amount: BigDecimal,
    val expected: BigDecimal,
    val unpaid: BigDecimal,
    val variance: CheckoffVariance,
    val receiptId: UUID?,
) {
    /** What the payment covers. */
    val credited: BigDecimal get() = amount - unpaid

    override fun toString(): String = "CheckoffRemittanceLine(id=$id, variance=$variance)"
}

/** Which lines of a remittance to list; a null criterion matches every line. */
data class RemittanceLineFilter(
    val variance: CheckoffVariance? = null,
    val memberId: UUID? = null,
    /** Those the payment does not cover, in full or in part, or those it does. */
    val unpaid: Boolean? = null,
)

/** What the people of one difference from the schedule come to. [toString] shows no amount. */
data class RemittanceVarianceTotal(
    val variance: CheckoffVariance,
    val people: Int,
    val expected: BigDecimal,
    val amount: BigDecimal,
    val unpaid: BigDecimal,
) {
    override fun toString(): String = "RemittanceVarianceTotal(variance=$variance, people=$people)"
}

/** A remittance by difference, and how far its crediting is. */
data class RemittanceSummary(
    /** One for each difference somebody has, in the order of [CheckoffVariance]. */
    val totals: List<RemittanceVarianceTotal>,
    /** The people the payment covers, in full or in part. */
    val toCredit: Int,
    /** Those of them who have their receipt. */
    val credited: Int,
)

/** Stores what employers say they deducted. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface CheckoffRemittanceStore {
    /** Inserts an `UPLOADED` remittance of [cycle], which the caller holds. */
    fun insert(
        cycle: CheckoffCycle,
        remittance: NewCheckoffRemittance,
        actorId: UUID,
    ): CheckoffRemittance

    /** One remittance of the tenant, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): CheckoffRemittance?

    /** Every remittance of [cycle], the first one first; each file is there once. */
    fun of(cycle: CheckoffCycle): List<CheckoffRemittance>

    /** A page of the remittances of [cycle], the latest first. */
    fun list(
        cycle: CheckoffCycle,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffRemittance>

    /** Whether one of [cycle] still waits for something. */
    fun isUndecided(cycle: CheckoffCycle): Boolean

    /** Whether [cycle] has the file already, unless it was refused, rejected or withdrawn. */
    fun isKnown(
        cycle: CheckoffCycle,
        contentDigest: String,
    ): Boolean

    /** Whether a remittance that was not dropped says what [receipt] is for. */
    fun isExplained(receipt: Receipt): Boolean

    /**
     * What each member was asked to pay in [cycle] and has not been credited with by an earlier
     * remittance; nobody who paid it all.
     */
    fun expectedIn(cycle: CheckoffCycle): Map<UUID, BigDecimal>

    /** Keeps the people of the locked [remittance] and what they come to. */
    fun markRead(
        remittance: CheckoffRemittance,
        matches: List<CheckoffMatch>,
    ): CheckoffRemittance

    /** Refuses the file of the locked [remittance]. */
    fun markRefused(
        remittance: CheckoffRemittance,
        findings: List<StatementFinding>,
    ): CheckoffRemittance

    /**
     * Names the payment of the locked [remittance] and writes [unpaid], by line: `PENDING` when
     * anybody stays unpaid, `APPROVED` when nobody does.
     */
    fun submit(
        remittance: CheckoffRemittance,
        receiptId: UUID,
        unpaid: Map<CheckoffRemittanceLine, BigDecimal>,
        actorId: UUID,
    ): CheckoffRemittance

    /** Decides on the locked [remittance], or drops it. */
    fun decide(
        remittance: CheckoffRemittance,
        to: CheckoffRemittanceStatus,
        reason: String?,
        actorId: UUID,
    ): CheckoffRemittance

    /** Moves the version of the locked [remittance] on, so that another crediting is queued. */
    fun touch(
        remittance: CheckoffRemittance,
        actorId: UUID,
    ): CheckoffRemittance

    /** Records that everybody the locked [remittance] pays for was credited. */
    fun markCredited(remittance: CheckoffRemittance): CheckoffRemittance

    /** Every line of [remittance] that says something was deducted. */
    fun payable(remittance: CheckoffRemittance): List<CheckoffRemittanceLine>

    /** The lines of [remittance] whose money no receipt has yet. */
    fun uncredited(remittance: CheckoffRemittance): List<UUID>

    /** One line, held `FOR UPDATE` when [forUpdate]. */
    fun line(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): CheckoffRemittanceLine?

    /** Records the receipt of the locked, uncredited [line]. */
    fun markLineCredited(
        organisationId: UUID,
        line: CheckoffRemittanceLine,
        receiptId: UUID,
    )

    /** A page of the lines of [remittance] that match [filter], in the order of the file. */
    fun lines(
        remittance: CheckoffRemittance,
        filter: RemittanceLineFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffRemittanceLine>

    /** What [remittance] comes to for each difference from the schedule, and what is credited. */
    fun summary(remittance: CheckoffRemittance): RemittanceSummary
}
