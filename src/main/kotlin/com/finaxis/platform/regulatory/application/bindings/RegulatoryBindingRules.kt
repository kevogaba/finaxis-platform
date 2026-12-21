package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.resolution.TenantPackBindingLookup
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The pack and market checks every regulatory binding act shares (#512, ADR 0060 D2 and D8;
 * decision I of the plan), and the pack reads the binding acts and the tenant detail need.
 *
 * A pack is acceptable for a tenant of a country when the deployment serves the country, the pack
 * exists, is `ACTIVE` and belongs to that country's market. [requirePackByCode] and
 * [requirePackById] take the pack's row `FOR SHARE` (through [RegulatoryPackStore.lockForShare]) on
 * the caller's transaction, so a retirement of the pack waits for the binding act that uses it.
 * They are called after the organisation and binding locks and before `business_date`, the lock
 * order of the plan.
 */
@Component
class RegulatoryBindingRules(
    private val markets: DeploymentMarkets,
    private val packs: RegulatoryPackStore,
    private val lookup: TenantPackBindingLookup,
) {
    /** Refuses `regulatory.market_not_deployed` when [countryCode] is not a deployed market. */
    fun requireDeployed(countryCode: String) {
        if (!markets.serves(countryCode)) throw RegulatoryBindingErrors.marketNotDeployed
    }

    /**
     * The pack named [packCode], locked `FOR SHARE`, for a tenant of [countryCode]. Refuses an
     * undeployed country, an unknown code, a retired pack and a pack of another market. Needs a
     * transaction.
     */
    fun requirePackByCode(
        countryCode: String,
        packCode: String,
    ): RegulatoryPack {
        requireDeployed(countryCode)
        val found =
            packs.findByCode(packCode) ?: throw RegulatoryBindingErrors.bindingPackNotFound
        return lockAcceptable(countryCode, found.id)
    }

    /**
     * The pack [packId] (a pending binding's), locked `FOR SHARE`, with the same checks as
     * [requirePackByCode]. Needs a transaction.
     */
    fun requirePackById(
        countryCode: String,
        packId: UUID,
    ): RegulatoryPack {
        requireDeployed(countryCode)
        return lockAcceptable(countryCode, packId)
    }

    /** The code of the pack [packId], or null when no pack has that id. Unlocked. */
    fun packCodeOf(packId: UUID): String? = packs.findById(packId)?.packCode

    /**
     * The code of the pack the tenant [organisationId] is bound to on [date] (an `ACTIVE` or
     * `ENDED` binding in its window), or null when none is. Unlocked.
     */
    fun packCodeInForceOn(
        organisationId: UUID,
        date: LocalDate,
    ): String? {
        val packId = lookup.boundPackId(organisationId, date) ?: return null
        return packCodeOf(packId)
    }

    /**
     * The market of the pack the tenant [organisationId] is bound to on [date] (an `ACTIVE` or
     * `ENDED` binding in its window), or null when none is. Unlocked.
     */
    fun marketInForceOn(
        organisationId: UUID,
        date: LocalDate,
    ): String? {
        val packId = lookup.boundPackId(organisationId, date) ?: return null
        return packs.findById(packId)?.marketCode
    }

    /**
     * Locks the pack [packId] `FOR SHARE` and refuses it unless it is `ACTIVE` and of the market of
     * [countryCode]. The status and market are read from the locked row.
     */
    private fun lockAcceptable(
        countryCode: String,
        packId: UUID,
    ): RegulatoryPack {
        val pack = packs.lockForShare(packId) ?: throw RegulatoryBindingErrors.bindingPackNotFound
        requireAcceptable(pack, countryCode)
        return pack
    }

    /**
     * Refuses a locked [pack] that is retired, or that belongs to a market other than
     * [countryCode].
     */
    private fun requireAcceptable(
        pack: RegulatoryPack,
        countryCode: String,
    ) {
        if (pack.status != RegulatoryPackStatus.ACTIVE) {
            throw RegulatoryBindingErrors.bindingPackRetired
        }
        if (pack.marketCode != countryCode) throw RegulatoryBindingErrors.bindingMarketMismatch
    }
}
