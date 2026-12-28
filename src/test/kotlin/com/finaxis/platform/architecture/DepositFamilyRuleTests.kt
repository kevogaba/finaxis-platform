package com.finaxis.platform.architecture

import com.finaxis.platform.deposits.adapter.outbound.persistence.BosaDepositProof
import com.finaxis.platform.deposits.adapter.outbound.persistence.BosaDepositStatements
import com.finaxis.platform.deposits.adapter.outbound.persistence.SavingsDepositProof
import com.finaxis.platform.deposits.adapter.outbound.persistence.SavingsDepositStatements
import com.finaxis.platform.deposits.application.account.MemberPositions
import com.finaxis.platform.deposits.application.opening.BosaOpeningDetail
import com.finaxis.platform.deposits.application.opening.SavingsInterestOpeningDetail
import com.finaxis.platform.deposits.application.opening.SavingsOpeningDetail
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One engine serves two families (ADR 0068 D3), so what differs between them has one home: only
 * the family policies name a family, and only the web adapter and what answers accounting for one
 * control account pick a policy. A service that asked "is this BOSA?" would be a second place where
 * the families' rules live.
 */
class DepositFamilyRuleTests {
    private val others: List<JavaClass> =
        ProductionClasses.all.filterNot { type ->
            HOMES.any { type.name == it || type.name.startsWith("$it$") }
        }

    @Test
    fun `only the family policies name a family`() {
        val offenders =
            others.flatMap { owner ->
                owner.fieldAccessesFromSelf
                    .filter { it.targetOwner.name == FAMILY && it.target.name in FAMILIES }
                    .map { "${owner.name} line ${it.lineNumber}" }
            }

        assertEquals(emptyList(), offenders, "ask the FamilyPolicy instead")
    }

    @Test
    fun `only a web adapter or a control account's answer picks a policy`() {
        val offenders =
            others
                .filterNot { it.packageName.startsWith(WEB) }
                .filterNot { it.name in CONTROL_ANSWERS || it.name in BOTH_FAMILIES }
                .flatMap { owner ->
                    owner.fieldAccessesFromSelf
                        .filter { it.targetOwner.name in POLICIES }
                        .map { "${owner.name} line ${it.lineNumber}" }
                }

        assertEquals(emptyList(), offenders, "take the FamilyPolicy as a parameter instead")
    }

    @Test
    fun `the rules see the uses they allow`() {
        // Non-vacuity: a rename would otherwise leave the rules above passing over nothing.
        val homes = ProductionClasses.all - others.toSet()
        assertTrue(
            homes.any { home -> home.fieldAccessesFromSelf.any { it.target.name in FAMILIES } },
        )
        POLICIES.forEach { policy ->
            assertTrue(
                others.any { other ->
                    other.fieldAccessesFromSelf.any { it.targetOwner.name == policy }
                },
                policy,
            )
        }
    }

    private companion object {
        const val DOMAIN = "com.finaxis.platform.deposits.domain"
        const val WEB = "com.finaxis.platform.deposits.adapter.inbound.web"
        const val FAMILY = "$DOMAIN.DepositFamily"

        /** Accounting asks one bean for each control class, so each is of one family. */
        val CONTROL_ANSWERS =
            setOf(
                BosaOpeningDetail::class.java.name,
                SavingsOpeningDetail::class.java.name,
                BosaDepositProof::class.java.name,
                SavingsDepositProof::class.java.name,
                SavingsInterestOpeningDetail::class.java.name,
                BosaDepositStatements::class.java.name,
                SavingsDepositStatements::class.java.name,
            )

        /** A lending module reads a member's positions of each family side by side. */
        val BOTH_FAMILIES = setOf(MemberPositions::class.java.name)
        val FAMILIES = setOf("BOSA", "FOSA")
        val POLICIES = setOf("$DOMAIN.BosaPolicy", "$DOMAIN.SavingsPolicy")
        val HOMES = POLICIES + "$DOMAIN.FamilyPolicy" + FAMILY
    }
}
