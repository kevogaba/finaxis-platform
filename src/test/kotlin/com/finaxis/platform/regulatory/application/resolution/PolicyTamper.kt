package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import org.jooq.DSLContext
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The tampering the policy tests plant (#510, ADR 0060 Q1): a revision copied with one citation
 * changed, and a version re-pointed at it. The copy is the application's (a parameter is
 * insert-only for it, and it runs inside the caller's transaction, which rolls back); the
 * re-point is the owner's, since V68 revoked the application's UPDATE on the revision and the
 * digest. The owner's connection is not bound to the test transaction, so a re-point is committed
 * at once: [restore] puts back what each re-pointed version held before, and a test class calls it
 * after every test.
 */
internal class PolicyTamper(
    private val appDsl: DSLContext,
    private val ownerDsl: DSLContext,
) {
    /** The original revision and digest of each version this tamper re-pointed, by id. */
    private val originals = ConcurrentHashMap<UUID, Pair<Int, String?>>()

    /** Copies revision 1 of [versionId] to revision 2, with [MARKET_CURRENCY] re-cited. */
    fun copyRevisionChangingCitation(versionId: UUID) {
        appDsl.execute(
            COPY_REVISION_CHANGING_CITATION,
            MARKET_CURRENCY,
            CHANGED_CITATION,
            versionId,
        )
    }

    /** Copies revision 1 of [versionId] to revision 2 unchanged. */
    fun copyRevisionUnchanged(versionId: UUID) {
        appDsl.execute(COPY_REVISION_UNCHANGED, versionId)
    }

    /**
     * Points [versionId] at [revision] with [digest], as the owner, keeping the first revision and
     * digest seen so that [restore] can put them back.
     */
    fun repoint(
        versionId: UUID,
        revision: Int,
        digest: String,
    ) {
        originals.putIfAbsent(versionId, originalOf(versionId))
        ownerDsl.execute(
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
        versionId: UUID,
        packCode: String,
        effectiveFrom: LocalDate,
        licenceClass: String,
    ) {
        copyRevisionChangingCitation(versionId)
        val revised =
            PolicyParameterSets.validated(licenceClass).map {
                if (it.parameterKey == MARKET_CURRENCY) {
                    it.copy(sourceCitation = CHANGED_CITATION)
                } else {
                    it
                }
            }
        repoint(
            versionId,
            revision = 2,
            digest = PackVersionDigest.of(packCode, 1, effectiveFrom, revised),
        )
    }

    /** Puts back the revision and digest of every version this tamper re-pointed. */
    fun restore() {
        originals.forEach { (versionId, original) ->
            ownerDsl.execute(
                "UPDATE public.regulatory_pack_version SET parameter_revision = ?, " +
                    "content_digest = ? WHERE id = ?",
                original.first,
                original.second,
                versionId,
            )
        }
        originals.clear()
    }

    private fun originalOf(versionId: UUID): Pair<Int, String?> {
        val row =
            checkNotNull(
                ownerDsl
                    .resultQuery(
                        "SELECT parameter_revision, content_digest " +
                            "FROM public.regulatory_pack_version WHERE id = ?",
                        versionId,
                    ).fetchOne(),
            ) { "No pack version $versionId to re-point." }
        return row.get(0, Int::class.java) to row.get(1, String::class.java)
    }

    companion object {
        /** The parameter key whose citation the re-point changes. */
        const val MARKET_CURRENCY = "market_currency"

        /** The citation the re-point writes in place of the approved one. */
        const val CHANGED_CITATION = "ISO 4217:2015"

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
}
