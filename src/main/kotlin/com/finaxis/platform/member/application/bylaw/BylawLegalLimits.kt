package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.regulatory.application.policy.BylawLimitsPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Which side of a legal limit a by-law must stay on. */
enum class BylawLimitKind {
    /** The by-law may not state more. */
    MAXIMUM,

    /** The by-law may not state less. */
    MINIMUM,
}

/** The furthest [value] the law lets a by-law go for [key]. */
data class BylawLegalLimit(
    val key: BylawParameterKey,
    val kind: BylawLimitKind,
    val value: Int,
) {
    /** Whether [stated] is within the limit; a stricter value always is. */
    fun allows(stated: Int): Boolean =
        when (kind) {
            BylawLimitKind.MAXIMUM -> stated <= value
            BylawLimitKind.MINIMUM -> stated >= value
        }
}

/** A by-law value looser than the law: what it states and the limit that applies instead. */
data class BylawLimitBreach(
    val stated: Int,
    val limit: BylawLegalLimit,
)

/** The values of [parameters] that go beyond these limits, in the order of the limits. */
fun List<BylawLegalLimit>.breachedBy(
    parameters: Map<BylawParameterKey, Any>,
): List<BylawLimitBreach> =
    mapNotNull { limit ->
        (parameters[limit.key] as Number?)
            ?.toInt()
            ?.takeUnless(limit::allows)
            ?.let { BylawLimitBreach(it, limit) }
    }

/** [parameters] with each value beyond these limits replaced by its limit. */
fun List<BylawLegalLimit>.appliedTo(
    parameters: Map<BylawParameterKey, Any>,
): Map<BylawParameterKey, Any> =
    parameters + breachedBy(parameters).associate { it.limit.key to it.limit.value }

/**
 * The legal limits on by-laws that a tenant's regulatory pack states (ADR 0062 P13). A by-law may
 * be stricter than the law, never looser. No market is named here: a limit changes with the pack.
 * To limit another whole-number by-law, add its pack key to [BylawLimitsPolicy] and to [SOURCES].
 */
@Component
class BylawLegalLimits(
    private val policy: RegulatoryPolicy,
) {
    /**
     * The limits that govern [organisationId] on [date]. A by-law is unlimited where the tenant
     * has no pack in force on the date, or where the pack states no value.
     */
    fun on(
        organisationId: UUID,
        date: LocalDate,
    ): List<BylawLegalLimit> {
        val pack =
            unlessAbsent { policy.forTenant(organisationId, date).bylaws } ?: return emptyList()
        return SOURCES.mapNotNull { source ->
            unlessAbsent { source.read(pack) }
                ?.let { BylawLegalLimit(source.key, source.kind, it.toInt()) }
        }
    }

    private fun <T> unlessAbsent(read: () -> T): T? =
        try {
            read()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    private class Source(
        val key: BylawParameterKey,
        val kind: BylawLimitKind,
        val read: (BylawLimitsPolicy) -> Long,
    )

    private companion object {
        val SOURCES =
            listOf(
                Source(
                    BylawParameterKey.EXIT_NOTICE_DAYS,
                    BylawLimitKind.MAXIMUM,
                    BylawLimitsPolicy::maxExitNoticeDays,
                ),
                Source(
                    BylawParameterKey.DORMANCY_MONTHS,
                    BylawLimitKind.MINIMUM,
                    BylawLimitsPolicy::minDormancyMonths,
                ),
                Source(
                    BylawParameterKey.SHARE_BUILDUP_MONTHS,
                    BylawLimitKind.MAXIMUM,
                    BylawLimitsPolicy::shareBuildupMonths,
                ),
            )

        val ABSENT =
            setOf(
                RegulatoryPolicyErrors.BINDING_MISSING,
                RegulatoryPolicyErrors.PACK_VERSION_MISSING,
                RegulatoryPolicyErrors.PARAMETER_MISSING,
            )
    }
}
