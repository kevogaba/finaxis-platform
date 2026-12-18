package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import java.time.LocalDate
import java.util.UUID

/**
 * Proposes a new `DRAFT` version of [packId] (#509, decision G). The actor is the maker, who
 * becomes the version's author; [parameters] are checked against the catalogue for the pack's
 * licence class.
 */
data class ProposePackVersionCommand(
    val actorId: UUID,
    val packId: UUID,
    val effectiveFrom: LocalDate,
    val changeSummary: String,
    val parameters: List<ProposedParameter>,
)

/** Replaces the parameters of a `DRAFT` version with a new revision (#509, decision G). */
data class AmendPackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
    val parameters: List<ProposedParameter>,
)

/** Submits a `DRAFT` version for a checker, recording its content digest (#509, decision H). */
data class SubmitPackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
)

/** Withdraws a `DRAFT` version by its author, with a reason (#509, decision E, W1). */
data class WithdrawPackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
    val reason: String,
)

/**
 * Returns a `PENDING_APPROVAL` version to its author, with the checker's reason (#509, decision E).
 */
data class ReturnPackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
    val reason: String,
)

/** Rejects a `PENDING_APPROVAL` version, with the checker's reason (#509, decision E). */
data class RejectPackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
    val reason: String,
)

/**
 * Approves a `PENDING_APPROVAL` version and supersedes its predecessor (#509, decision J).
 */
data class ApprovePackVersionCommand(
    val actorId: UUID,
    val versionId: UUID,
)
