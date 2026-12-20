package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant's regulatory profile (#513, row 18, decision K): the pack bound to the tenant on its
 * current business date, the version in force, the languages it may present in and the cited
 * parameters of that version's current revision.
 *
 * @property organisationId the tenant the profile describes
 * @property businessDate the tenant's current business date the version was resolved on
 * @property pack the bound pack
 * @property version the version in force on [businessDate]
 * @property supportedLanguages the languages the snapshot allows (W7)
 * @property defaultLanguage the language the snapshot defaults to (W7)
 * @property parameters every stored parameter of [version] at its current revision, by key
 */
data class RegulatoryProfile(
    val organisationId: UUID,
    val businessDate: LocalDate,
    val pack: RegulatoryPack,
    val version: RegulatoryPackVersion,
    val supportedLanguages: List<String>,
    val defaultLanguage: String,
    val parameters: List<RegulatoryParameter>,
)

/**
 * The `@GatedRead` read of a tenant's regulatory profile (#513, row 18).
 *
 * The caller must hold `regulatory_policy.view` tenant-wide in [organisationId] (checked first).
 * The platform organisation has no profile and is refused as unbound (`regulatory.binding_missing`)
 * after that check and before any read. A tenant with no business date, or no binding in force, is
 * also `regulatory.binding_missing`; a bound pack with no version in force is
 * `regulatory.pack_version_missing`. The profile shows no pending or scheduled change.
 */
@Service
class RegulatoryProfileQueryService(
    private val permissions: RegulatoryPermissionGuard,
    private val policy: RegulatoryPolicy,
    private val bindings: BindingQueryStore,
    private val packs: PackQueryStore,
    private val parameters: RegulatoryParameterStore,
) {
    /** The regulatory profile of [organisationId], for a holder of `regulatory_policy.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun profile(
        actor: RegulatoryActor,
        organisationId: UUID,
    ): RegulatoryProfile {
        permissions.requireTenantPermission(
            actor.actorId,
            organisationId,
            RegulatoryPermissions.POLICY_VIEW,
        )
        if (organisationId == PlatformOrganisation.ID) throw RegulatoryPolicyErrors.bindingMissing
        val businessDate =
            bindings.currentBusinessDate(organisationId)
                ?: throw RegulatoryPolicyErrors.bindingMissing
        val snapshot = policy.forTenant(organisationId, businessDate)
        val version =
            checkNotNull(packs.findVersionById(snapshot.packVersionId)) {
                "A policy snapshot names a version that is not stored."
            }
        val pack =
            checkNotNull(packs.findPack(version.packId)) {
                "A stored version names a pack that is not stored."
            }
        return RegulatoryProfile(
            organisationId = organisationId,
            businessDate = businessDate,
            pack = pack,
            version = version,
            supportedLanguages = snapshot.supportedLanguages(),
            defaultLanguage = snapshot.defaultLanguage(),
            parameters = parameters.findByRevision(version.id, version.parameterRevision),
        )
    }
}
