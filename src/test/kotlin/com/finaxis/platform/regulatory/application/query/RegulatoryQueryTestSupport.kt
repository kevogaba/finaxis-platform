package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.TestLicenceClasses
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.AmendPackVersionCommand
import com.finaxis.platform.regulatory.application.packs.ApprovePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.PackVersionTestSupport
import com.finaxis.platform.regulatory.application.packs.ProposePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.SubmitPackVersionCommand
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Fixtures shared by the regulatory query-service tests (#513): a pack with a fresh licence class,
 * a user account with no grant, and versions driven through the real proposal and decision
 * services. The owner writes the rows the application role may not (packs, users).
 *
 * Licence classes come from [TestLicenceClasses], one process-wide counter, so no two packs of a
 * context share one; the market and the years are the reserved ones of the test plan.
 */
internal class RegulatoryQueryTestSupport(
    private val ownerDsl: DSLContext,
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
) {
    private val schema = RegulatorySchemaFixture(ownerDsl, ownerDsl)

    /** A pack the test wrote: its id, its code and its licence class. */
    data class QueryPack(
        val id: UUID,
        val packCode: String,
        val licenceClass: String,
    )

    /** A fresh `ACTIVE` pack of [market] with a licence class no other pack holds. */
    fun freshPack(market: String): QueryPack {
        val licenceClass = nextLicenceClass()
        val draft =
            PackDraft(marketCode = market, regulator = REGULATOR, licenceClass = licenceClass)
        val id = schema.insertPackRow(draft)
        return QueryPack(id, draft.packCode, licenceClass)
    }

    /** A user account with no grant of any kind, as the owner inserts it. */
    fun bareUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        ownerDsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@platform-operator.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** The full parameter set of [pack]'s licence class, the catalogue's valid samples. */
    fun parametersOf(pack: QueryPack): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(pack.licenceClass)

    /** [parameters] with the `default_language` value replaced by [language]. */
    fun withDefaultLanguage(
        parameters: List<ProposedParameter>,
        language: String,
    ): List<ProposedParameter> =
        parameters.map { parameter ->
            if (parameter.parameterKey == DEFAULT_LANGUAGE) {
                parameter.copy(valueJson = "\"$language\"")
            } else {
                parameter
            }
        }

    /** A `DRAFT` of [pack] starting [from], proposed by [maker]. */
    fun draft(
        maker: UUID,
        pack: QueryPack,
        from: LocalDate,
        parameters: List<ProposedParameter> = parametersOf(pack),
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(maker, pack.id, from, SUMMARY, parameters),
            )
        }

    /** [versionId] amended by [maker] to carry [parameters]: one new revision. */
    fun amend(
        maker: UUID,
        pack: QueryPack,
        versionId: UUID,
        parameters: List<ProposedParameter>,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.amend(AmendPackVersionCommand(maker, versionId, parameters, pack.id))
        }

    /** A version of [pack] proposed by [maker], submitted and approved by [checker]. */
    fun approved(
        maker: UUID,
        checker: UUID,
        pack: QueryPack,
        from: LocalDate,
        parameters: List<ProposedParameter> = parametersOf(pack),
    ): RegulatoryPackVersion {
        val proposed = draft(maker, pack, from, parameters)
        withRequestContext {
            proposals.submit(
                SubmitPackVersionCommand(maker, proposed.id, pack.id),
            )
        }
        return withRequestContext {
            decisions.approve(ApprovePackVersionCommand(checker, proposed.id, pack.id))
        }
    }

    private fun nextLicenceClass(): String = TestLicenceClasses.next()

    companion object {
        /** The regulator of every pack this support writes. */
        const val REGULATOR = "R513"

        /** The change summary every proposal carries. */
        const val SUMMARY = "Query test version"

        /** The language key the tests vary to tell two versions apart. */
        const val DEFAULT_LANGUAGE = "default_language"
    }
}
