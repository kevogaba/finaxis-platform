package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.adapter.outbound.verification.ManualIdentityVerification
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.FallbackReason
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Which source checks an identity (ADR 0062 D8), and the contract of the port: a NIDA adapter,
 * stubbed here because no live one exists, is chosen when the pack names it.
 */
class IdentitySourcesTests {
    private val manual = ManualIdentityVerification()

    private val nida =
        object : IdentityVerification {
            override val source = IdentityVerificationSource.NIDA

            override fun check(attestation: IdentityAttestation) =
                IdentityEvidence(VerificationOutcome.VERIFIED, null, "nida-1")
        }

    private fun sources(
        adapters: List<IdentityVerification> = listOf(manual),
        businessDate: LocalDate? = TODAY,
        answer: () -> PolicySnapshot,
    ) = IdentitySources(
        adapters,
        object : MemberBusinessDateLookup {
            override fun currentBusinessDate(organisationId: UUID) = businessDate

            override fun lockCurrentBusinessDate(organisationId: UUID) = businessDate
        },
        object : RegulatoryPolicy {
            override fun forTenant(
                organisationId: UUID,
                businessDate: LocalDate,
            ) = answer()

            override fun forPack(
                packCode: String,
                date: LocalDate,
            ) = answer()
        },
    )

    private fun naming(source: IdentityVerificationSource?) =
        PolicySnapshot(
            uuidV7(),
            uuidV7(),
            1,
            TODAY,
            listOfNotNull(
                source?.let { RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE to it },
            ).toMap(),
        )

    @Test
    fun `a live source without an adapter is MANUAL with the reason`() {
        listOf(IdentityVerificationSource.NIDA, IdentityVerificationSource.IPRS).forEach {
            val selected = sources { naming(it) }.select(uuidV7())

            assertEquals(manual, selected.adapter)
            assertEquals(FallbackReason.SOURCE_NOT_CONFIGURED, selected.fallback)
        }
    }

    @Test
    fun `a configured adapter of the pack's source is used`() {
        val selected =
            sources(listOf(manual, nida)) { naming(IdentityVerificationSource.NIDA) }
                .select(uuidV7())

        assertEquals(nida, selected.adapter)
        assertNull(selected.fallback)
    }

    @Test
    fun `no source, no value and no binding are plain MANUAL`() {
        listOf(
            sources { naming(IdentityVerificationSource.MANUAL) },
            sources { naming(null) },
            sources { throw RegulatoryPolicyErrors.bindingMissing },
        ).forEach {
            val selected = it.select(uuidV7())

            assertEquals(manual, selected.adapter)
            assertNull(selected.fallback)
        }
    }

    @Test
    fun `another refusal of the policy and a missing business date fail the check`() {
        assertFailsWith<ConflictException> {
            sources { throw RegulatoryPolicyErrors.packVersionMissing }.select(uuidV7())
        }
        assertFailsWith<ConflictException> {
            sources(businessDate = null) { naming(null) }.select(uuidV7())
        }
    }

    @Test
    fun `the manual adapter records what the officer attests and no reference`() {
        val evidence =
            manual.check(
                IdentityAttestation(VerificationOutcome.NOT_VERIFIED, DocumentSeen.PASSPORT),
            )

        assertEquals(
            IdentityEvidence(VerificationOutcome.NOT_VERIFIED, DocumentSeen.PASSPORT, null),
            evidence,
        )
    }

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2027, 1, 4)
    }
}
