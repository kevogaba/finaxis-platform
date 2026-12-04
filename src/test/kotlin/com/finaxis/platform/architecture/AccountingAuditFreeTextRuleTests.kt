package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.auditcopy.AuditCommandCopyFixture
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.importer.ClassFileImporter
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
 *   rest) take `reason`, `before` and `after` directly, and
 * - no accounting class, the factory included, calls `AuditCommand.copy` (#386): a copy of a
 *   finished command can re-add the `reason`, `before` or `after` the factory has no parameter
 *   for, which the first rule does not see because `copy` is a method call, not a constructor call
 *   from the accounting class.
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
    fun `no accounting class copies an audit command`() {
        val offenders = copyCalls(accounting)

        assertEquals(
            emptyList(),
            offenders,
            "a copy of an AuditCommand can put back the reason, before or after that " +
                "AccountingAuditCommands has no parameter for, and the row would keep it for " +
                "seven years in front of every audit.view holder. Build the command with the " +
                "factory and pass it on unchanged (#386): $offenders",
        )
    }

    @Test
    fun `the copy rule sees a copy that adds free text, and the copies outside accounting`() {
        // Non-vacuity, both ways round. The fixture is the defect the rule exists for, outside the
        // production import; AuditService's own convenience writers copy commands, so the detector
        // must see them there too, or an empty accounting list proves nothing.
        val fixture = ClassFileImporter().importClasses(AuditCommandCopyFixture::class.java)
        assertTrue(
            copyCalls(
                fixture.toList(),
            ).any { it.startsWith(AuditCommandCopyFixture::class.java.name) },
            "the copy rule did not see the fixture's copy",
        )
        assertTrue(
            copyCalls(ProductionClasses.all.toList()).any { it.startsWith(AUDIT_SERVICE) },
            "the copy rule did not see AuditService's own copies",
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

    /** Every call to `AuditCommand.copy`, its default-argument bridge included, by caller. */
    private fun copyCalls(classes: List<JavaClass>): List<String> =
        classes
            .flatMap { owner ->
                owner.methodCallsFromSelf
                    .filter { it.targetOwner.name == AUDIT_COMMAND }
                    .filter { it.target.name == COPY || it.target.name == COPY_DEFAULT }
                    .map { "${owner.name} line ${it.lineNumber}" }
            }.sorted()

    private fun JavaClass.isFactory(): Boolean = name == FACTORY || name.startsWith("$FACTORY$")

    private companion object {
        const val ACCOUNTING_PACKAGE = "com.finaxis.platform.accounting"
        const val FACTORY = "com.finaxis.platform.accounting.application.AccountingAuditCommands"
        const val AUDIT_COMMAND = "com.finaxis.platform.common.audit.AuditCommand"
        const val AUDIT_SERVICE = "com.finaxis.platform.common.audit.AuditService"

        const val COPY = "copy"
        const val COPY_DEFAULT = "copy${'$'}default"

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
