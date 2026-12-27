package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.jooq.tables.records.SuspenseItemRecord
import com.finaxis.platform.jooq.tables.records.SuspenseResolutionRecord
import com.finaxis.platform.payments.application.suspense.SuspenseClaim
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseResolution
import com.finaxis.platform.payments.domain.RequestedPart
import com.finaxis.platform.payments.domain.SuspenseResolutionKind
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.jooq.JSONB
import tools.jackson.databind.json.JsonMapper

private val MAPPER: JsonMapper = JsonMapper.builder().build()

/** The parts a person stated, as the column keeps them; an amount is a decimal string. */
internal fun List<RequestedPart>.toJson(): JSONB =
    JSONB.valueOf(
        MAPPER.writeValueAsString(
            map {
                mapOf(
                    "type" to it.type.name,
                    "reference" to it.reference,
                    "amount" to it.amount.toPlainString(),
                )
            },
        ),
    )

private fun JSONB.toParts(): List<RequestedPart> =
    MAPPER.readTree(data()).toList().map {
        RequestedPart(
            type = ObligationType.valueOf(it.path("type").asString()),
            reference = it.path("reference").asString(),
            amount = it.path("amount").asString().toBigDecimal(),
        )
    }

/** One item. */
internal fun SuspenseItemRecord.toItem() =
    SuspenseItem(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        receiptId = checkNotNull(receiptId),
        branchId = checkNotNull(branchId),
        amount = checkNotNull(amount),
        currencyCode = checkNotNull(currencyCode),
        status = SuspenseStatus.valueOf(checkNotNull(status)),
        openedOn = checkNotNull(openedOn),
        resolveBy = resolveBy,
        escalateOn = escalateOn,
        escalatedOn = escalatedOn,
        closedOn = closedOn,
        openingJournalId = checkNotNull(openingJournalId),
        releaseJournalId = releaseJournalId,
        rowVersion = checkNotNull(rowVersion),
    )

/** One resolution. */
internal fun SuspenseResolutionRecord.toResolution() =
    SuspenseResolution(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        itemId = checkNotNull(suspenseItemId),
        claim =
            SuspenseClaim(
                kind = SuspenseResolutionKind.valueOf(checkNotNull(kind)),
                memberId = memberId,
                employerId = employerId,
                split = split?.toParts(),
                refundReference = refundReference,
                reason = checkNotNull(requestReason),
            ),
        status = SuspenseResolutionStatus.valueOf(checkNotNull(status)),
        requestedBy = checkNotNull(proposedBy),
        requestedAt = checkNotNull(proposedAt).toInstant(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.toInstant(),
        decisionReason = decisionReason,
        selfApproved = checkNotNull(selfApproved),
        rowVersion = checkNotNull(rowVersion),
    )
