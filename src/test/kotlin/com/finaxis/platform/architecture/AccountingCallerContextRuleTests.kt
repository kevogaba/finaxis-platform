package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.common.persistence.SystemActor
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The accounting caller-context rules (#364, SEC-06), in place before the first accounting route
 * (#52) exists.
 *
 * An accounting command names its actor and organisation, and the services authorise that actor in
 * that organisation: the command is therefore only as trustworthy as whoever built it. Two rules
 * keep it honest. **An accounting inbound adapter builds a command only from the ambient caller
 * context** (it depends on `AccountingContextLookup`, the module's one reader of it, and never
 * names the system actor), so a route cannot pass a client-chosen actor through. **Every
 * state-changing accounting service reconciles** the command's actor and organisation with the
 * ambient context (`AccountingContextLookup.reconcile`, directly or through
 * `AccountingControls`), so an in-process caller that built one wrongly is refused before anything
 * is read.
 *
 * Structural, not path-complete, like `ReadGateRules`: it proves the dependency exists, and the
 * integration suites prove the services call it first.
 */
class AccountingCallerContextRuleTests {
    @Test
    fun `accounting inbound adapters build commands only from the ambient caller context`() {
        inboundAdapterRule(ACCOUNTING_INBOUND).check(ProductionClasses.all)
    }

    @Test
    fun `the inbound adapter rule refuses an adapter that builds a command from its caller`() {
        // The production set has no accounting route yet, so the rule above is satisfied by having
        // nothing to check. This proves it would bite: the same rule over two fixtures refuses the
        // one that builds a command from caller-supplied identity, and only that one.
        val fixtures: JavaClasses = ClassFileImporter().importPackages(FIXTURE_PACKAGE)
        val result = inboundAdapterRule("$FIXTURE_PACKAGE..").evaluate(fixtures)

        assertTrue(result.hasViolation())
        val violations = result.failureReport.details
        assertEquals(1, violations.size, violations.toString())
        assertTrue(
            violations.single().contains("BuildsCommandFromItsCaller"),
            violations.toString(),
        )
    }

    @Test
    fun `every state-changing accounting service reconciles the command with the request`() {
        val services =
            ProductionClasses.all.filter { candidate ->
                candidate.packageName.startsWith(ACCOUNTING_APPLICATION) &&
                    !candidate.isInterface &&
                    candidate.simpleName.endsWith(SERVICE_SUFFIX) &&
                    takesACommand(candidate)
            }
        // Non-vacuity: the services this rule exists for are among those it checks, the one it
        // exempts among them.
        val names = services.map { it.simpleName }.toSet()
        assertTrue(
            names.containsAll(
                setOf(
                    "ChartOfAccountsService",
                    "GlAccountLifecycleService",
                    "FiscalPeriodLifecycleService",
                    "ManualJournalService",
                    "PostingRuleService",
                    "JournalReversalService",
                    "DefaultPostingService",
                ),
            ),
            "the rule no longer sees the accounting services it governs: $names",
        )

        val offenders =
            services
                .filter { it.name !in RECONCILED_ELSEWHERE }
                .filterNot { reconciles(it) }
                .map { it.name }

        assertEquals(
            emptyList(),
            offenders,
            "a state-changing accounting service must reconcile the command's actor and " +
                "organisation with AccountingContextLookup before it acts (#364): $offenders",
        )
    }

    private fun takesACommand(service: JavaClass): Boolean =
        service.methods.any { method ->
            JavaModifier.PUBLIC in method.modifiers &&
                method.rawParameterTypes.any { it.simpleName.endsWith(COMMAND_SUFFIX) }
        }

    private fun reconciles(service: JavaClass): Boolean =
        service.allFields.any { it.rawType.name in RECONCILERS } ||
            service.constructors.any { constructor ->
                constructor.rawParameterTypes.any { it.name in RECONCILERS }
            }

    private fun inboundAdapterRule(packagePattern: String): ArchRule =
        classes()
            .that()
            .resideInAPackage(packagePattern)
            .should(buildCommandsOnlyFromTheAmbientContext())
            .allowEmptyShould(true)
            .because(
                "an accounting command is only as trustworthy as whoever built it: a route takes " +
                    "the actor and organisation from the request, never from its caller (#364)",
            )

    private fun buildCommandsOnlyFromTheAmbientContext() =
        object : ArchCondition<JavaClass>(
            "build accounting commands only from the ambient caller context",
        ) {
            override fun check(
                item: JavaClass,
                events: ConditionEvents,
            ) {
                val builds =
                    item.constructorCallsFromSelf.any { call ->
                        val target = call.targetOwner
                        target.packageName.startsWith(ACCOUNTING_ROOT) &&
                            (
                                target.simpleName.endsWith(COMMAND_SUFFIX) ||
                                    target.simpleName == ACCOUNTING_CONTEXT
                            )
                    }
                val readsTheContext =
                    item.allFields.any {
                        it.rawType.name == AccountingContextLookup::class.java.name
                    } ||
                        item.constructors.any { constructor ->
                            constructor.rawParameterTypes.any {
                                it.name == AccountingContextLookup::class.java.name
                            }
                        }
                val namesTheSystemActor =
                    item.directDependenciesFromSelf.any {
                        it.targetClass.name == SystemActor::class.java.name
                    }
                if (builds && !readsTheContext) {
                    events.add(
                        SimpleConditionEvent.violated(
                            item,
                            "${item.name} builds an accounting command without reading " +
                                "AccountingContextLookup",
                        ),
                    )
                }
                if (namesTheSystemActor) {
                    events.add(
                        SimpleConditionEvent.violated(item, "${item.name} names SystemActor"),
                    )
                }
            }
        }

    private companion object {
        const val ACCOUNTING_ROOT = "com.finaxis.platform.accounting"
        const val ACCOUNTING_APPLICATION = "$ACCOUNTING_ROOT.application"
        const val ACCOUNTING_INBOUND = "$ACCOUNTING_ROOT.adapter.inbound.."
        const val FIXTURE_PACKAGE =
            "com.finaxis.platform.architecture.fixtures.callercontext.adapter.inbound"
        const val COMMAND_SUFFIX = "Command"

        /**
         * By name, not by `@Service`: `DefaultPostingService` is registered by a `@Bean` method,
         * and a rule keyed on the stereotype would never see it.
         */
        const val SERVICE_SUFFIX = "Service"
        const val ACCOUNTING_CONTEXT = "AccountingContext"

        val RECONCILERS =
            setOf(AccountingControls::class.java.name, AccountingContextLookup::class.java.name)

        /**
         * Services whose commands are reconciled by the collaborator they hand them to, with where.
         * `DefaultPostingService` is the cross-module posting port: every command it accepts goes
         * straight to `PostingEngine.post`, whose first act is `reconcileContext` against the
         * ambient context (required, not optional, there).
         */
        val RECONCILED_ELSEWHERE =
            setOf("com.finaxis.platform.accounting.application.ledger.DefaultPostingService")
    }
}
