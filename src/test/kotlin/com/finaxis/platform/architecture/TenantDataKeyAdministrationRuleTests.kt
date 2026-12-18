package com.finaxis.platform.architecture

import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.lifecycle.application.TenantDataKeyAdministrationService
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Only the platform's administration service rotates, destroys or re-wraps a tenant data key
 * (#505, ADR 0060 W6). Those three operations are person acts under `tenant_data_key.rotate`, and
 * the administration service is where that permission and the platform organisation refusal are
 * checked. A second caller would rotate or destroy a key with no such check, so the build refuses
 * one, as it refuses a second caller of the permission-free proof entry points.
 */
class TenantDataKeyAdministrationRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the administration service rotates destroys or re-wraps data keys`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the key administration") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(TenantDataKeyAdministrationService::class.java) &&
                            !input.isEquivalentTo(TenantDataKeyService::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("a key-changing operation") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(TenantDataKeyService::class.java) &&
                            input.target.name in CHANGING_OPERATIONS
                },
            ).because(
                "rotate, destroy and the KEK re-wrap are person acts under " +
                    "tenant_data_key.rotate, checked in the platform organisation by " +
                    "TenantDataKeyAdministrationService alone",
            ).check(production)
    }

    @Test
    fun `the administration service reaches each key-changing operation`() {
        // Without this, a rename of the three operations would leave the rule above vacuous.
        val reached =
            production
                .get(TenantDataKeyAdministrationService::class.java)
                .accessesFromSelf
                .filter { it.targetOwner.isEquivalentTo(TenantDataKeyService::class.java) }
                .map { it.target.name }
                .toSet()

        assertTrue(
            reached.containsAll(CHANGING_OPERATIONS),
            "the administration service must call $CHANGING_OPERATIONS, reached $reached",
        )
    }

    private companion object {
        val CHANGING_OPERATIONS = setOf("rotate", "destroy", "rewrapUnderCurrentKek")
    }
}
