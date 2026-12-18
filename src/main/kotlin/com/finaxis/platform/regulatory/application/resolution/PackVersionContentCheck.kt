package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.application.packs.PackVersionStoredParameters
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLogEntry
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.springframework.stereotype.Component

/**
 * Why a version's stored content no longer matches what was approved (ADR 0060 Q1, decision H).
 * Closed: the telemetry tags are these names, lower-cased.
 */
enum class ContentMismatchReason {
    /** The recomputed digest of the stored content differs from the version's digest. */
    DIGEST,

    /** The version has no `APPROVE` transition-log row. */
    APPROVAL_RECORD_MISSING,

    /** The version has more than one `APPROVE` row; the lifecycle graph allows one. */
    APPROVAL_RECORD_AMBIGUOUS,

    /** The `APPROVE` row's recorded digest differs from the version's, or is absent. */
    APPROVAL_DIGEST,

    /** The `APPROVE` row's recorded parameter revision differs from the version's, or is absent. */
    APPROVAL_REVISION,
}

/**
 * The content check's answer (decision H): [Verified] carries the stored revision in canonical
 * form; [Mismatch] carries the first failing reason, never a value or a digest.
 */
sealed interface ContentVerdict {
    /** The content matches its approval; [parameters] is the stored revision, canonicalised. */
    data class Verified(
        val parameters: List<ValidatedParameter>,
    ) : ContentVerdict

    /** The content does not match its approval, for [reason]. */
    data class Mismatch(
        val reason: ContentMismatchReason,
    ) : ContentVerdict
}

/**
 * Checks a version's stored content against its approval (ADR 0060 Q1, decision H): the recomputed
 * digest first, then the one `APPROVE` row, its digest and its parameter revision. It reads the
 * approved content as stored and never re-judges it against the catalogue (decision I), so a later
 * catalogue release cannot make this check refuse an approved version. The decoder can: a stored
 * value type that differs from the catalogue's makes the load refuse with a 500 that names the
 * key (counted as a load `error`), so such a change needs a new version first. It opens no
 * transaction of its own: it joins the caller's, so the sweep can read its parameters and log rows
 * as one snapshot.
 *
 * The residual this check does not see (decision O3, pinned by its integration tests): the
 * application role can UPDATE a version's `status`, `approved_by` and `approved_at` and INSERT log
 * rows. So a version with no genuine `APPROVE` row (inserted whole, or promoted in place from a
 * draft, pending or rejected status) verifies once exactly one planted, consistent `APPROVE` row is
 * added. Without that row it is `APPROVAL_RECORD_MISSING`.
 *
 * A second residual, which this check does not detect at all: the same grant lets the role move the
 * newest version to `CANCELLED` and reopen its `SUPERSEDED` predecessor as `APPROVED` with an open
 * end date. The predecessor's digest and its one `APPROVE` row are genuine, so it verifies, and the
 * demoted version is never swept. See `docs/database/regulatory-erd.md`, "The residual".
 *
 * Stored content that cannot be read, canonicalised or digested (a value over the catalogue's cap,
 * or nested too deep) can only have been planted, since approved content passed the catalogue. So
 * it is reported as `DIGEST` rather than thrown; the reason names nothing of the content.
 */
@Component
class PackVersionContentCheck(
    private val storedParameters: PackVersionStoredParameters,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
) {
    /** Decision H, in its order; the first failure is the reason. Reads only. */
    fun check(
        version: RegulatoryPackVersion,
        pack: RegulatoryPack,
    ): ContentVerdict {
        val parameters =
            try {
                storedParameters.revision(version)
            } catch (_: IllegalArgumentException) {
                return ContentVerdict.Mismatch(ContentMismatchReason.DIGEST)
            }
        val approvals =
            transitionLog.listForVersion(version.id).filter {
                it.transitionName == RegulatoryPackVersionTransition.APPROVE.name
            }
        val reason = mismatchOf(version, pack, parameters, approvals)
        return reason?.let { ContentVerdict.Mismatch(it) } ?: ContentVerdict.Verified(parameters)
    }

    /** The first failing check of decision H, or null when the content matches its approval. */
    private fun mismatchOf(
        version: RegulatoryPackVersion,
        pack: RegulatoryPack,
        parameters: List<ValidatedParameter>,
        approvals: List<RegulatoryPackVersionTransitionLogEntry>,
    ): ContentMismatchReason? {
        val recomputed = recomputedDigest(version, pack, parameters)
        return when {
            recomputed == null || recomputed != version.contentDigest -> {
                ContentMismatchReason.DIGEST
            }

            approvals.isEmpty() -> {
                ContentMismatchReason.APPROVAL_RECORD_MISSING
            }

            approvals.size > 1 -> {
                ContentMismatchReason.APPROVAL_RECORD_AMBIGUOUS
            }

            approvalDigest(approvals.single()) != version.contentDigest -> {
                ContentMismatchReason.APPROVAL_DIGEST
            }

            approvalRevision(approvals.single()) != version.parameterRevision -> {
                ContentMismatchReason.APPROVAL_REVISION
            }

            else -> {
                null
            }
        }
    }

    /**
     * The digest of the stored content, or null when it cannot be digested: the digest's writer
     * refuses a value over the cap, and the canonical writer refuses one it cannot represent.
     */
    private fun recomputedDigest(
        version: RegulatoryPackVersion,
        pack: RegulatoryPack,
        parameters: List<ValidatedParameter>,
    ): String? =
        try {
            PackVersionDigest.of(
                pack.packCode,
                version.versionNumber,
                version.effectiveFrom,
                parameters,
            )
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IllegalStateException) {
            null
        }

    /** The digest the approval recorded, or null when the row records none. */
    private fun approvalDigest(row: RegulatoryPackVersionTransitionLogEntry): String? =
        CanonicalJson
            .parseOrNull(row.metadataJson)
            ?.get(CONTENT_DIGEST)
            ?.takeIf { it.isTextual }
            ?.asText()

    /** The parameter revision the approval recorded, or null when the row records none. */
    private fun approvalRevision(row: RegulatoryPackVersionTransitionLogEntry): Int? =
        CanonicalJson
            .parseOrNull(row.metadataJson)
            ?.get(PARAMETER_REVISION)
            ?.takeIf { it.isInt }
            ?.asInt()

    private companion object {
        /** The metadata key the approval writes its digest under (`PackVersionDecisionService`). */
        const val CONTENT_DIGEST = "contentDigest"

        /** The metadata key the approval writes its parameter revision under. */
        const val PARAMETER_REVISION = "parameterRevision"
    }
}
