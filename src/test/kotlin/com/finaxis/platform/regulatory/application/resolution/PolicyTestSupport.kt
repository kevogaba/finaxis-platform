package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.ApprovePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.ProposePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.SubmitPackVersionCommand
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Builds packs and approved versions for the content-check and policy tests (#510). Every pack is
 * `TIER3A` under its own regulator, `regulatorPrefix` plus a counter, so the full typed parameter
 * set validates and `uq_regulatory_pack_identity` never collides (decision P). Packs are written
 * as the owner; each approval uses a fresh maker and checker.
 */
internal class PolicyTestSupport(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val schema: RegulatorySchemaFixture,
    private val tenants: TenantAdminOrganisationFixture,
) {
    /** One pack as the tests address it: its id and its code. */
    data class PackRef(
        val id: UUID,
        val packCode: String,
    )

    /**
     * Inserts an `ACTIVE` `TIER3A` pack in [market] under a fresh regulator, [regulatorPrefix] plus
     * a counter.
     */
    fun pack(
        market: String,
        regulatorPrefix: String,
    ): PackRef {
        val draft =
            PackDraft(
                marketCode = market,
                regulator = regulatorPrefix + regulators.incrementAndGet(),
                licenceClass = LICENCE_CLASS,
            )
        return PackRef(schema.insertPackRow(draft), draft.packCode)
    }

    /** Proposes and submits a version of [pack] from [effectiveFrom], leaving it pending. */
    fun pending(
        pack: PackRef,
        effectiveFrom: LocalDate,
        parameters: List<ProposedParameter> = PolicyParameterSets.everyKey(LICENCE_CLASS),
    ): RegulatoryPackVersion {
        val maker = tenants.createPlatformOperator("policy-maker")
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, effectiveFrom, "Summary", parameters),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    /** Proposes, submits and approves a version of [pack] from [effectiveFrom]. */
    fun approve(
        pack: PackRef,
        effectiveFrom: LocalDate,
        parameters: List<ProposedParameter> = PolicyParameterSets.everyKey(LICENCE_CLASS),
    ): RegulatoryPackVersion {
        val pending = pending(pack, effectiveFrom, parameters)
        val checker = tenants.createPlatformOperator("policy-checker")
        return withRequestContext {
            decisions.approve(ApprovePackVersionCommand(checker, pending.id))
        }
    }

    private companion object {
        const val LICENCE_CLASS = "TIER3A"
        val regulators = AtomicInteger()
    }
}
