package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import org.jooq.DSLContext
import java.time.LocalDate
import java.util.UUID

/**
 * The tampering the policy tests plant as the application role (#510, ADR 0060 Q1): a revision
 * copied with one citation changed, and a version re-pointed at it. Every caller runs inside a
 * transaction it rolls back, so no tampered row is committed into the shared database.
 */
internal object PolicyTamper {
    /** The parameter key whose citation the re-point changes. */
    const val MARKET_CURRENCY = "market_currency"

    /** The citation the re-point writes in place of the approved one. */
    const val CHANGED_CITATION = "ISO 4217:2015"

    /** Copies revision 1 of [versionId] to revision 2, with [MARKET_CURRENCY] re-cited. */
    fun copyRevisionChangingCitation(
        appDsl: DSLContext,
        versionId: UUID,
    ) {
        appDsl.execute(
            COPY_REVISION_CHANGING_CITATION,
            MARKET_CURRENCY,
            CHANGED_CITATION,
            versionId,
        )
    }

    /** Copies revision 1 of [versionId] to revision 2 unchanged. */
    fun copyRevisionUnchanged(
        appDsl: DSLContext,
        versionId: UUID,
    ) {
        appDsl.execute(COPY_REVISION_UNCHANGED, versionId)
    }

    /** Points [versionId] at [revision] with [digest], as the application role. */
    fun repoint(
        appDsl: DSLContext,
        versionId: UUID,
        revision: Int,
        digest: String,
    ) {
        appDsl.execute(
            "UPDATE public.regulatory_pack_version SET parameter_revision = ?, " +
                "content_digest = ? WHERE id = ?",
            revision,
            digest,
            versionId,
        )
    }

    /**
     * Re-points [versionId], the first version of [packCode] effective [effectiveFrom], to a
     * revision 2 that changes one citation, with the digest of that revision. The approval's
     * recorded digest then disagrees (`APPROVAL_DIGEST`).
     */
    fun repointWithChangedCitation(
        appDsl: DSLContext,
        versionId: UUID,
        packCode: String,
        effectiveFrom: LocalDate,
        licenceClass: String,
    ) {
        copyRevisionChangingCitation(appDsl, versionId)
        val revised =
            PolicyParameterSets.validated(licenceClass).map {
                if (it.parameterKey == MARKET_CURRENCY) {
                    it.copy(sourceCitation = CHANGED_CITATION)
                } else {
                    it
                }
            }
        repoint(
            appDsl,
            versionId,
            revision = 2,
            digest = PackVersionDigest.of(packCode, 1, effectiveFrom, revised),
        )
    }

    /** Copies revision 1 to revision 2, replacing one key's citation with a bound value. */
    private const val COPY_REVISION_CHANGING_CITATION =
        "INSERT INTO public.regulatory_parameter (pack_version_id, parameter_revision, " +
            "parameter_key, value_type, value, source_citation, created_at, created_by) " +
            "SELECT pack_version_id, 2, parameter_key, value_type, value, " +
            "CASE WHEN parameter_key = ? THEN ? ELSE source_citation END, " +
            "pg_catalog.now(), created_by FROM public.regulatory_parameter " +
            "WHERE pack_version_id = ? AND parameter_revision = 1"

    /** Copies revision 1 to revision 2 unchanged. */
    private const val COPY_REVISION_UNCHANGED =
        "INSERT INTO public.regulatory_parameter (pack_version_id, parameter_revision, " +
            "parameter_key, value_type, value, source_citation, created_at, created_by) " +
            "SELECT pack_version_id, 2, parameter_key, value_type, value, source_citation, " +
            "pg_catalog.now(), created_by FROM public.regulatory_parameter " +
            "WHERE pack_version_id = ? AND parameter_revision = 1"
}
