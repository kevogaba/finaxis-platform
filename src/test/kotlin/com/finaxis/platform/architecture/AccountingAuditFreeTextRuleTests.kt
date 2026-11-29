package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Accounting reaches `audit_event` through one door, and that door has no free-text parameter
 * (#366, ADR 0007).
 *
 * `audit_event` is append-only with a retention floor of 2,555 days (`V36`, ADR 0042), and every
 * `audit.view` holder reads it, `IAM_ADMIN` and `PLATFORM_SUPPORT` among them, with no accounting
 * permission. A narrative, a reason or a reference that lands in it is therefore kept for seven
 * years and cannot be redacted. `AccountingAuditCommands` builds every accounting audit command and
 * offers no `reason`, `before` or `after`, and a metadata key outside its documented allow-list is
 * refused. These rules make it the only way in:
 *
 * - no accounting class other than the factory constructs an `AuditCommand`, so nothing can pass a
 *   `reason = ...` around it, and
 * - the only `AuditService` methods accounting calls are `record` and `recordIndependently`, which
 *   take a finished command. The convenience writers (`recordSuccess`, `recordFailure`, and the
 *   rest) take `reason`, `before` and `after` directly.
 *
 * Both are bytecode rules: a call is a call however the source spells it, so a named argument, a
 * default or a helper function cannot hide one. Each is paired with a check that it sees the calls
 * it exists to police, because an empty offender list means nothing from a detector that has
 * stopped detecting.
 */
class AccountingAuditFreeTextRuleTests {
    private val accounting: List<JavaClass> =
        ProductionClasses.all.filter { it.packageName.startsWith(ACCOUNTING_PACKAGE) }

    @Test
    fun `only the audit command factory builds an audit command in accounting`() {
        val offenders =
            accounting
                .filterNot { it.isFactory() }
                .flatMap { owner ->
                    owner.constructorCallsFromSelf
                        .filter { it.targetOwner.name == AUDIT_COMMAND }
                        .map { "${owner.name} line ${it.lineNumber}" }
                }.sorted()

        assertEquals(
            emptyList(),
            offenders,
            "accounting builds audit commands only through AccountingAuditCommands, which has no " +
                "reason, before or after and refuses a metadata key outside its allow-list. " +
                "Constructing an AuditCommand elsewhere lets free text reach audit_event, which " +
                "keeps it for at least seven years and shows it to every audit.view holder " +
                "(#366): $offenders",
        )
    }

    @Test
    fun `accounting calls the audit service only with a finished command`() {
        val offenders =
            accounting
                .filterNot { it.isFactory() }
                .flatMap { owner ->
                    owner.methodCallsFromSelf
                        .filter { it.targetOwner.name == AUDIT_SERVICE }
                        .filter { it.target.name !in FINISHED_COMMAND_METHODS }
                        .map { "${owner.name} line ${it.lineNumber} calls ${it.target.name}" }
                }.sorted()

        assertEquals(
            emptyList(),
            offenders,
            "recordSuccess, recordFailure and the other convenience writers take reason, before " +
                "and after directly, which is the path AccountingAuditCommands closes. Build the " +
                "command with it and call record or recordIndependently (#366): $offenders",
        )
    }

    @Test
    fun `the rules see the factory's constructor call and the services' record calls`() {
        // Non-vacuity. Were the factory renamed or moved, the first rule would flag every writer
        // and the second would still pass over code that no longer goes through it; were the
        // writers to stop calling the audit service the lists below would be empty and both rules
        // would pass over nothing.
        val factories = accounting.filter { it.isFactory() }
        assertTrue(factories.isNotEmpty(), "the factory is not in $ACCOUNTING_PACKAGE")
        assertTrue(
            factories.any { factory ->
                factory.constructorCallsFromSelf.any { it.targetOwner.name == AUDIT_COMMAND }
            },
            "the factory is expected to be the one place that constructs an AuditCommand",
        )

        val writers =
            accounting
                .filter { owner ->
                    owner.methodCallsFromSelf.any {
                        it.targetOwner.name == AUDIT_SERVICE &&
                            it.target.name in FINISHED_COMMAND_METHODS
                    }
                }.map { it.simpleName }
        assertTrue(
            writers.containsAll(EXPECTED_WRITERS),
            "accounting writers seen: $writers; expected at least $EXPECTED_WRITERS",
        )
    }

    private fun JavaClass.isFactory(): Boolean = name == FACTORY || name.startsWith("$FACTORY$")

    private companion object {
        const val ACCOUNTING_PACKAGE = "com.finaxis.platform.accounting"
        const val FACTORY = "com.finaxis.platform.accounting.application.AccountingAuditCommands"
        const val AUDIT_COMMAND = "com.finaxis.platform.common.audit.AuditCommand"
        const val AUDIT_SERVICE = "com.finaxis.platform.common.audit.AuditService"

        val FINISHED_COMMAND_METHODS = setOf("record", "recordIndependently")

        /** A sample of the writers that exist today, enough to prove the detector is looking. */
        val EXPECTED_WRITERS =
            listOf(
                "ManualJournalService",
                "JournalReversalService",
                "ControlAccountReconciliationService",
                "PostingPeriodResolver",
            )
    }
}
