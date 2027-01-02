package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoanPhase
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.GuarantorEligibilityResult
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberMandate
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.shares.DividendPayoutRoute
import com.finaxis.platform.shares.ShareOffsetKind
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import org.junit.jupiter.api.Test

private const val BASE_PACKAGE = "com.finaxis.platform"

/**
 * Project-specific architecture rules that keep adapters, application services, and domain
 * model separated as the modular monolith grows.
 */
class HexagonalArchitectureTest {
    private val importedClasses: JavaClasses = ProductionClasses.all

    @Test
    fun `inbound adapters do not depend on persistence adapters`() {
        noClasses()
            .that()
            .resideInAPackage("..adapter.inbound..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..adapter.outbound.persistence..")
            .check(importedClasses)
    }

    @Test
    fun `domain does not depend on adapters or configuration`() {
        noClasses()
            .that()
            .resideInAPackage("..domain..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("..adapter..", "..config..")
            .check(importedClasses)
    }

    @Test
    fun `application services do not depend on inbound web adapters`() {
        noClasses()
            .that()
            .resideInAPackage("..application..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("..adapter.inbound.web..", "..adapter.inbound.security..")
            .check(importedClasses)
    }

    @Test
    fun `persistence adapters do not depend on inbound adapters`() {
        noClasses()
            .that()
            .resideInAPackage("..adapter.outbound..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..adapter.inbound..")
            .check(importedClasses)
    }

    @Test
    fun `core layers do not depend on generated jooq schema metadata`() {
        noClasses()
            .that()
            .resideInAnyPackage("..domain..", "..application..", "..adapter.inbound..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("com.finaxis.platform.jooq..")
            .check(importedClasses)
    }

    @Test
    fun `web adapters do not depend directly on Spring Data repositories`() {
        noClasses()
            .that()
            .resideInAPackage("..adapter.inbound.web..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("org.springframework.data.repository..")
            .check(importedClasses)
    }

    @Test
    fun `web adapters do not depend on outbox broker JobRunr or Keycloak infrastructure`() {
        noClasses()
            .that()
            .resideInAPackage("..adapter.inbound.web..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "org.springframework.amqp..",
                "io.namastack.outbox..",
                "org.jobrunr..",
                "org.keycloak..",
            ).check(importedClasses)
    }

    @Test
    fun `web adapters only depend on approved layers and infrastructure`() {
        classes()
            .that()
            .resideInAPackage("..adapter.inbound.web..")
            .should()
            .onlyDependOnClassesThat(
                // Exactly one class of accounting's root package, not the package: the
                // enumeration an account request and response carry, which the module publishes
                // for other modules. Accounting's adapters and config stay out of reach.
                JavaClass.Predicates
                    .equivalentTo(ControlSubledgerKind::class.java)
                    // And exactly one of member's: the kind of member a request and response carry,
                    // published for `SocietyPolicy` consumers (#534).
                    .or(JavaClass.Predicates.equivalentTo(MemberType::class.java))
                    // And the signing rule a signatory request and response carry, published with
                    // `MemberMandates` (#541).
                    .or(JavaClass.Predicates.equivalentTo(MandateRule::class.java))
                    // And an exit's kind, published with `MemberExitClearance` (#547).
                    .or(JavaClass.Predicates.equivalentTo(MemberExitKind::class.java))
                    // And what a consent entry names, published with `MemberConsents` (#542).
                    .or(JavaClass.Predicates.equivalentTo(ConsentPurpose::class.java))
                    .or(JavaClass.Predicates.equivalentTo(ConsentChannel::class.java))
                    // And the values of `MemberStandings`, the port products ask and the
                    // standing route answers (#546).
                    .or(JavaClass.Predicates.equivalentTo(MemberStanding::class.java))
                    .or(JavaClass.Predicates.equivalentTo(MemberMandate::class.java))
                    .or(JavaClass.Predicates.equivalentTo(MemberStandingStatus::class.java))
                    .or(JavaClass.Predicates.equivalentTo(StandingReason::class.java))
                    .or(JavaClass.Predicates.equivalentTo(AcknowledgementPurpose::class.java))
                    .or(JavaClass.Predicates.equivalentTo(AcknowledgementStatus::class.java))
                    .or(JavaClass.Predicates.equivalentTo(AcknowledgementMethod::class.java))
                    .or(
                        JavaClass.Predicates.equivalentTo(
                            GuarantorEligibilityResult::class.java,
                        ),
                    ).or(JavaClass.Predicates.equivalentTo(MemberAcknowledgement::class.java))
                    // And what other modules hold of a member, published with `MemberHoldings` and
                    // answered by the access export (#554).
                    .or(JavaClass.Predicates.equivalentTo(MemberHolding::class.java))
                    .or(JavaClass.Predicates.equivalentTo(MemberHoldingEntry::class.java))
                    // And what an appropriation set aside for a dividend, published with
                    // `AppropriatedFunds` (#559).
                    .or(JavaClass.Predicates.equivalentTo(AppropriatedFund::class.java))
                    // And where a member's dividend goes, published with the port that the savings
                    // module serves (#594).
                    .or(JavaClass.Predicates.equivalentTo(DividendPayoutRoute::class.java))
                    // And why shares pay a loan, published with `ShareOffsets` (#611).
                    .or(JavaClass.Predicates.equivalentTo(ShareOffsetKind::class.java))
                    // And what may secure a loan, published with `LoanSecurity` (#613).
                    .or(JavaClass.Predicates.equivalentTo(SecurityKind::class.java))
                    // And the loan a guarantor is told of, published with `SecuredLoans` (#625).
                    .or(JavaClass.Predicates.equivalentTo(SecuredCredit::class.java))
                    .or(JavaClass.Predicates.equivalentTo(SecuredLoan::class.java))
                    .or(JavaClass.Predicates.equivalentTo(SecuredLoanPhase::class.java))
                    .or(JavaClass.Predicates.equivalentTo(GuaranteeReleaseRule::class.java))
                    // And a line of a member's statement, published by accounting with the
                    // statement contract (#439).
                    .or(JavaClass.Predicates.equivalentTo(SubledgerMovement::class.java))
                    .or(
                        JavaClass.Predicates.resideInAnyPackage(
                            "..adapter.inbound.web..",
                            "..application..",
                            "..domain..",
                            "com.finaxis.platform.common..",
                            "com.finaxis.platform.lifecycle",
                            "java..",
                            "javax..",
                            "jakarta..",
                            "kotlin..",
                            "com.fasterxml.jackson.annotation..",
                            "org.springframework..",
                            "org.jetbrains.annotations..",
                            "io.swagger..",
                            "tools.jackson..",
                        ),
                    ),
            ).check(importedClasses)
    }

    @Test
    fun `top-level application packages are cycle free`() {
        slices()
            .matching("$BASE_PACKAGE.(*)..")
            .should()
            .beFreeOfCycles()
            .check(importedClasses)
    }
}
