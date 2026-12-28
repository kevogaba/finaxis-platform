package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuild
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationEvidenceKeys
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationRun
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val AMOUNT_EXAMPLE = "1000.000000"

/**
 * Request payload of a reconciliation run: the date to prove and, optionally, one branch.
 *
 * **There is no tolerance here, and no identity** (ADR 0046, ADR 0051 decision 10): the tolerance
 * a run applies is the deployment's policy, and the actor and organisation are the caller's.
 * The account is the path's.
 */
data class RunReconciliationRequest(
    @field:NotNull
    @field:Schema(example = "31-01-2027", description = "dd-MM-yyyy; not after the business date.")
    val asOfDate: LocalDate? = null,
    @field:Schema(
        nullable = true,
        description = "Prove one branch of the tenant; absent proves the whole tenant.",
    )
    val branchId: UUID? = null,
)

/**
 * Request payload of a break's sign-off. The reason is optional on the wire because the service
 * owns that a sign-off requires one, bounds its length and records a missing or over-long one as
 * a `DENIED` audit row (#389), so the body carries no constraint that would answer first.
 */
data class ResolveReconciliationRequest(
    @field:Schema(description = "Why the break is signed off; required, at most 500 characters.")
    val reason: String? = null,
)

/**
 * One reconciliation run: the evidence of a proof of one control account.
 *
 * Every balance is a plain decimal string, never rescaled. [tolerance] and [toleranceSource] are
 * output only: the deployment's policy, as the run applied it. [detail] is the sub-ledger
 * provider's drill-down, which the provider contract bounds to identifiers, counts, flags and
 * dates (`SubledgerDetailPolicy`); accounting's own facts are the typed fields beside it.
 */
data class ReconciliationRunResponse(
    val id: UUID,
    val accountId: UUID,
    @field:Schema(nullable = true, description = "The branch proved; null is the whole tenant.")
    val branchId: UUID?,
    val subledgerKind: ControlSubledgerKind,
    val asOfDate: LocalDate,
    val currencyCode: String,
    val status: ReconciliationStatus,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val glBalance: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val subledgerBalance: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val difference: String,
    @field:Schema(
        type = "string",
        example = "0.000000",
        description = "The deployment's tolerance this run applied; policy, never input.",
    )
    val tolerance: String,
    @field:Schema(nullable = true, description = "EXACT when the tolerance is zero.")
    val toleranceSource: String?,
    val provider: String,
    @field:Schema(nullable = true)
    val positionCount: Long?,
    @field:Schema(nullable = true, description = "The snapshot both sides were read from.")
    val snapshotId: String?,
    @field:Schema(nullable = true, description = "The projection checkpoint the GL side used.")
    val glCheckpointDate: LocalDate?,
    @field:Schema(nullable = true, description = "The projection's watermark when it was read.")
    val glProjectionWatermark: LocalDate?,
    @field:Schema(description = "The provider's drill-down: identifiers, counts, flags, dates.")
    val detail: Map<String, Any?>,
    @field:Schema(nullable = true)
    val resolutionReason: String?,
    @field:Schema(nullable = true)
    val resolvedBy: UUID?,
    @field:Schema(nullable = true, description = "ISO-8601 offset date-time.")
    val resolvedAt: OffsetDateTime?,
    @field:Schema(nullable = true)
    val runBy: UUID?,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val runAt: OffsetDateTime,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** One accepted operator rebuild of the daily-balance projection, with the reason given. */
data class DailyBalanceRebuildResponse(
    val accountId: UUID,
    @field:Schema(nullable = true, description = "Null: every series of the account.")
    val branchId: UUID?,
    val fromDate: LocalDate,
    val reason: String,
    val seriesRebuilt: Int,
    val builtForBusinessDate: LocalDate,
    val actorId: UUID,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val rebuiltAt: OffsetDateTime,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a run onto its public representation; balances are the stored plain decimals. */
fun ReconciliationRun.toResponse(people: Map<UUID, ActorRef>? = null): ReconciliationRunResponse =
    ReconciliationRunResponse(
        id = id,
        accountId = accountId,
        branchId = branchId,
        subledgerKind = kind,
        asOfDate = asOfDate,
        currencyCode = currencyCode,
        status = status,
        glBalance = glBalance.toPlainString(),
        subledgerBalance = subledgerBalance.toPlainString(),
        difference = difference.toPlainString(),
        tolerance = tolerance.toPlainString(),
        toleranceSource = detail[ReconciliationEvidenceKeys.TOLERANCE_SOURCE] as? String,
        provider = provider,
        positionCount = (detail[ReconciliationEvidenceKeys.POSITION_COUNT] as? Number)?.toLong(),
        snapshotId = detail[ReconciliationEvidenceKeys.SNAPSHOT_ID] as? String,
        glCheckpointDate =
            (detail[ReconciliationEvidenceKeys.GL_CHECKPOINT_DATE] as? String)
                ?.let(LocalDate::parse),
        glProjectionWatermark =
            (detail[ReconciliationEvidenceKeys.GL_PROJECTION_WATERMARK] as? String)
                ?.let(LocalDate::parse),
        detail =
            detail
                .filterKeys { it !in ReconciliationEvidenceKeys.ACCOUNTING_KEYS }
                .mapValues { (_, value) -> value.asPlainValue() },
        resolutionReason = resolutionReason,
        resolvedBy = resolvedBy,
        resolvedAt = resolvedAt?.atOffset(ZoneOffset.UTC),
        runBy = runBy,
        runAt = runAt.atOffset(ZoneOffset.UTC),
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun ReconciliationRun.personIds() = listOf(runBy, resolvedBy)

/** Projects one rebuild's evidence onto its public representation. */
fun DailyBalanceRebuild.toResponse(
    people: Map<UUID, ActorRef>? = null,
): DailyBalanceRebuildResponse =
    DailyBalanceRebuildResponse(
        accountId = accountId,
        branchId = branchId,
        fromDate = fromDate,
        reason = reason,
        seriesRebuilt = seriesRebuilt,
        builtForBusinessDate = builtForBusinessDate,
        actorId = actorId,
        rebuiltAt = rebuiltAt.atOffset(ZoneOffset.UTC),
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun DailyBalanceRebuild.personIds() = listOf(actorId)

/** A decimal in a provider's detail is a plain string, so no client's float parser rounds it. */
private fun Any?.asPlainValue(): Any? = if (this is BigDecimal) toPlainString() else this
