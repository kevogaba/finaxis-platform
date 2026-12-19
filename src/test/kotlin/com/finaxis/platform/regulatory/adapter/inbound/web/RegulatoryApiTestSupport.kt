package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.regulatory.TestLicenceClasses
import com.finaxis.platform.regulatory.application.packs.PackVersionTestSupport
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import org.jooq.DSLContext
import java.util.UUID

/**
 * The shared helpers of the regulatory MockMvc tests (#513): the bearer tokens of a platform
 * person and a tenant person, fresh packs with their own licence class, the JSON body of a
 * parameter set, and a platform operator. Every pack is written by the owner in the reserved
 * markets of the test plan (`XU` for pack routes, `XV` for bindings and the profile).
 */
internal class RegulatoryApiTestSupport(
    ownerDsl: DSLContext,
    private val codec: ApiJsonCodec,
    private val fixture: TenantAdminOrganisationFixture,
) {
    private val schema = RegulatorySchemaFixture(ownerDsl, ownerDsl)

    /** A pack the test wrote: its id, its code and its licence class. */
    data class RegulatoryPackRef(
        val id: UUID,
        val code: String,
        val licenceClass: String,
    )

    /** A platform-organisation bearer token carrying [permissions] as its authorities. */
    fun platformToken(
        userId: UUID,
        vararg permissions: String,
    ): AppPrincipalAuthenticationToken = token(userId, PlatformOrganisation.ID, permissions)

    /** A tenant bearer token for [organisationId] carrying [permissions] as its authorities. */
    fun tenantToken(
        userId: UUID,
        organisationId: UUID,
        vararg permissions: String,
    ): AppPrincipalAuthenticationToken = token(userId, organisationId, permissions)

    /** A fresh `ACTIVE` pack of [market] with a licence class no other pack of the JVM holds. */
    fun freshPack(market: String): RegulatoryPackRef {
        val licenceClass = TestLicenceClasses.next()
        val draft =
            PackDraft(marketCode = market, regulator = REGULATOR, licenceClass = licenceClass)
        val id = schema.insertPackRow(draft)
        return RegulatoryPackRef(id, draft.packCode, licenceClass)
    }

    /**
     * The request body parameters of [licenceClass]'s full valid set, as the wire carries them.
     * [override] replaces the value of one key with the JSON text it names.
     */
    fun parametersJson(
        licenceClass: String,
        override: Pair<String, String>? = null,
    ): String {
        val parameters =
            PackVersionTestSupport.everyClassSet(licenceClass).map { parameter ->
                val valueJson =
                    if (override != null && parameter.parameterKey == override.first) {
                        override.second
                    } else {
                        parameter.valueJson
                    }
                mapOf(
                    "parameter_key" to parameter.parameterKey,
                    "value" to codec.mapper.readTree(valueJson),
                    "source_citation" to parameter.sourceCitation,
                )
            }
        return codec.mapper.writeValueAsString(parameters)
    }

    /** A platform operator with `PLATFORM_SUPER_ADMIN`, seeded through the fixture. */
    fun seedPlatformPerson(label: String): UUID = fixture.createPlatformOperator(label)

    private fun token(
        userId: UUID,
        organisationId: UUID,
        permissions: Array<out String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = userId,
            keycloakSubject = "user-$userId",
            organisationId = organisationId,
            membershipId = uuidV7(),
            email = "user@regulatory.test",
            fullName = "Regulatory Test User",
            permissions = permissions.toSet(),
        ),
    )

    private companion object {
        /** The regulator of every pack these helpers write. */
        const val REGULATOR = "R513"
    }
}
