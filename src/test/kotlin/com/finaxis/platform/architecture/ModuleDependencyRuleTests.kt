package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test

/**
 * Focused module-coupling rules for production packages that must stay independent of framework,
 * adapter, and cross-module internals as the foundation grows.
 */
class ModuleDependencyRuleTests {
    private val productionClasses: JavaClasses = ProductionClasses.all

    @Test
    fun `domain packages do not depend on adapter or framework infrastructure`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform..domain..")
            .and()
            // package-info carries Spring Modulith's @NamedInterface, which declares the module
            // boundary rather than introducing a runtime dependency from domain code.
            .haveSimpleNameNotEndingWith("package-info")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform..adapter..",
                "org.springframework..",
                "org.jooq..",
                "io.namastack..",
            ).check(productionClasses)
    }

    @Test
    fun `notifications module does not reach back into lifecycle or iam internals`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform.notifications..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform.lifecycle..",
                "com.finaxis.platform.iam..",
            ).check(productionClasses)
    }

    @Test
    fun `common audit does not depend on any domain module`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform.common.audit..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform.accounting..",
                "com.finaxis.platform.iam..",
                "com.finaxis.platform.lifecycle..",
                "com.finaxis.platform.notifications..",
            ).check(productionClasses)
    }

    @Test
    fun `no production code depends on a message broker's client`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "org.springframework.amqp..",
                "org.springframework.kafka..",
                "org.springframework.jms..",
                "io.nats..",
            ).because(
                "work after a commit goes through the Namastack outbox and runs in the process; " +
                    "see " +
                    "docs/adr/0063-in-process-outbox-dispatch-and-failure-model.md",
            ).check(productionClasses)
    }
}
