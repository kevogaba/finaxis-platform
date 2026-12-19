package com.finaxis.platform.architecture

import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.resolution.PolicySnapshots
import com.finaxis.platform.regulatory.application.resolution.RegulatoryPolicyTelemetry
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * The regulatory policy's three boundary rules (ADR 0060 W3 and decision M of #510). Production
 * is `ProductionClasses.all`. Each rule that forbids something is also run over a planted fixture
 * that does it, so a rule that silently stops matching fails here.
 *
 * 1. Other modules read market rules only through `regulatory::policy` (the named interface) or
 *    the module's base package, which holds the permission port `RegulatoryPermissionGuard` and
 *    the tenant binding port `TenantRegulatoryBindings` (#512).
 *    The rule runs over production (`ProductionClasses.all`, root `com.finaxis.platform` classes
 *    included) and the one fixture package, and nothing else: it does not police test code, and
 *    tests legitimately reach internals. Spring Modulith's `verify()` already refuses a dependency
 *    on a non-exposed type; this rule is the explicit, exact-package restatement of it.
 * 2. Only `PolicySnapshots` constructs a `PolicySnapshot`, so a snapshot's values are always the
 *    decoder's (ADR 0060 decision C).
 * 3. Inside `regulatory`, only [RegulatoryPolicyTelemetry] writes meters (ADR 0052 style).
 */
class RegulatoryPolicyBoundaryRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importPackages(FIXTURE_PACKAGE)
    }

    @Test
    fun `other modules use only the policy interface, the permission port and the binding port`() {
        dependencyRule().check(production)
    }

    @Test
    fun `a class reaching into regulatory internals is refused`() {
        val violations = dependencyRule().evaluate(fixtures)

        assertTrue(violations.hasViolation(), "the rule let a reach into internals through")
        assertTrue(
            violations.failureReport.details.any { it.contains("RegulatoryInternalsReach") },
            "the violation must name the fixture: ${violations.failureReport.details}",
        )
    }

    @Test
    fun `only PolicySnapshots constructs a policy snapshot`() {
        snapshotConstructionRule().check(production)
    }

    @Test
    fun `a class constructing a policy snapshot is refused`() {
        val violations = snapshotConstructionRule().evaluate(fixtures)

        assertTrue(violations.hasViolation(), "the rule let a forged snapshot through")
        assertTrue(
            violations.failureReport.details.any { it.contains("SnapshotForgery") },
            "the violation must name the fixture: ${violations.failureReport.details}",
        )
    }

    @Test
    fun `only the regulatory telemetry writes meters in regulatory`() {
        meterRule().check(production)
    }

    private fun dependencyRule(): ArchRule =
        noClasses()
            .that()
            .resideOutsideOfPackage(REGULATORY_TREE)
            .should()
            .dependOnClassesThat(
                object : DescribedPredicate<JavaClass>("are regulatory internals") {
                    override fun test(input: JavaClass): Boolean =
                        input.packageName.startsWith(REGULATORY) &&
                            input.packageName !in PUBLIC_PACKAGES
                },
            ).because(
                "modules read market rules only through regulatory::policy (ADR 0060 W3); " +
                    "the permission port and the tenant binding port in the base package are " +
                    "the only other exposed types",
            )

    private fun snapshotConstructionRule(): ArchRule =
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are neither PolicySnapshots nor its type") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNested(input, PolicySnapshots::class.java) &&
                            !isOrNested(input, PolicySnapshot::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("a policy snapshot constructor") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.target.name == CONSTRUCTOR &&
                            input.targetOwner.isEquivalentTo(PolicySnapshot::class.java)
                },
            ).because(
                "a policy snapshot's values are the decoder's, checked at load; only " +
                    "PolicySnapshots.of may build one (ADR 0060 decision C)",
            )

    private fun meterRule(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(REGULATORY_TREE)
            .and(
                object : DescribedPredicate<JavaClass>("are not the regulatory telemetry") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNested(input, RegulatoryPolicyTelemetry::class.java)
                },
            ).should()
            .dependOnClassesThat()
            .resideInAPackage("io.micrometer..")
            .because(
                "the regulatory meters are written in one class, with closed tags (ADR 0060 " +
                    "decision L)",
            )

    /** Whether [candidate] is [owner] or one of its nested classes. */
    private fun isOrNested(
        candidate: JavaClass,
        owner: Class<*>,
    ): Boolean = candidate.isEquivalentTo(owner) || candidate.name.startsWith("${owner.name}$")

    private companion object {
        const val REGULATORY = "com.finaxis.platform.regulatory"
        const val REGULATORY_TREE = "com.finaxis.platform.regulatory.."
        const val CONSTRUCTOR = "<init>"
        const val FIXTURE_PACKAGE = "com.finaxis.platform.architecture.fixtures.regulatorypolicy"

        /**
         * The two packages another module may depend on: the API and the permission port. Exact
         * match, as `@NamedInterface("policy")` is. Future grouped views of the snapshot stay in
         * `application.policy` itself; a sub-package must widen both this set and the annotation.
         */
        val PUBLIC_PACKAGES = setOf(REGULATORY, "$REGULATORY.application.policy")
    }
}
