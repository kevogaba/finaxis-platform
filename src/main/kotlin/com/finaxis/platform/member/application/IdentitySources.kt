package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.domain.FallbackReason
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.util.UUID

/** The adapter a check uses, and why it is not the pack's source when it is not. */
data class SelectedIdentitySource(
    val adapter: IdentityVerification,
    val fallback: FallbackReason?,
)

/** Chooses the source of a tenant's identity checks (ADR 0062 D8); the client never does. */
@Component
class IdentitySources(
    private val adapters: List<IdentityVerification>,
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
) {
    /**
     * The adapter of the pack's source, or `MANUAL` with the reason when none is configured. A
     * tenant with no binding in force, or a pack that names no source, is plain `MANUAL`; any
     * other refusal of the policy fails the check.
     */
    fun select(organisationId: UUID): SelectedIdentitySource {
        val named = named(organisationId)
        adapters
            .firstOrNull { it.source == named }
            ?.let { return SelectedIdentitySource(it, null) }
        val manual = adapters.first { it.source == IdentityVerificationSource.MANUAL }
        return SelectedIdentitySource(manual, FallbackReason.SOURCE_NOT_CONFIGURED)
    }

    private fun named(organisationId: UUID): IdentityVerificationSource {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        return try {
            policy.forTenant(organisationId, businessDate).identity.identityVerificationSource()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            IdentityVerificationSource.MANUAL
        }
    }

    private companion object {
        val ABSENT =
            setOf(RegulatoryPolicyErrors.BINDING_MISSING, RegulatoryPolicyErrors.PARAMETER_MISSING)
    }
}
