package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.architecture.KotlinSourceText
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every accounting permission code is checked somewhere, or is knowingly not yet (#398, #405).
 *
 * A permission nothing checks is worse than none: an administrator who grants or withholds it
 * believes they have decided something. `accounting_report.export` was that code until the
 * trial-balance export route (#52, ADR 0051): seeded by `V5`, granted to the administrators and
 * checked by nothing until an export existed. The list held nothing for a while and now holds the
 * two revaluation codes (`V54`, #445) until the run service and its routes arrive. The
 * catalogue is held to a rule: each code in [AccountingPermissions] is either
 * **passed to a permission guard** by production accounting code, or listed in
 * [KNOWINGLY_UNENFORCED] with the reason and the issue that will enforce it. The test fails both
 * ways: a new code with neither, and an allow-listed code that has gained a check (so its entry is
 * removed, and the allow-list never outlives the gap it records).
 *
 * "Passed to a guard" is decided from the source text (the constants are `const val` and inlined,
 * so the compiled classes carry the string, not a reference to the constant): a reference counts
 * only when the innermost call enclosing it is one of [GUARDS]. Until #405 any reference
 * outside a comment counted, so a code named in a list, a log line, a comparison or a constant
 * assignment passed as enforced. A reference in an `if` or `when` branch inside a guard's argument
 * still counts (`requireTenantPermission(a, b, if (mine) UPDATE else APPROVE)`); one in an `if`
 * condition does not. A `move` call passing `permissionAlreadyChecked = true` skips its check, so a
 * reference in it does not count. Comments and string literals are not code and are never read.
 *
 * The scan is lexical, and two limits follow: a guard is matched by function name, not receiver,
 * so any call named `requireTenantPermission` counts; and the net for unlisted guards looks only
 * at functions with a parameter named `permissionCode`, so a guard taking its code under another
 * name is not noticed.
 */
class AccountingPermissionEnforcementCoverageTests {
    @Test
    fun `every accounting permission is enforced or knowingly listed as not yet enforced`() {
        val unenforced = constants().filterKeys { it !in enforcedConstants() }.values.toSet()

        assertEquals(
            KNOWINGLY_UNENFORCED.keys,
            unenforced,
            "a code nothing passes to a permission guard must be listed with its reason and " +
                "issue, and a listed code that has gained a check must be removed from the list",
        )
    }

    @Test
    fun `the scan sees the codes it should, so it cannot pass by reading nothing`() {
        val constants = constants()
        val enforced = enforcedConstants()

        assertEquals(AccountingPermissions.ALL, constants.values.toSet())
        assertTrue("JOURNAL_REVERSE" in enforced, "a known check is found: $enforced")
        assertTrue("ACCOUNTING_REPORT_EXPORT" in enforced, "the export route checks its code")
        assertTrue("GL_ACCOUNT_SUBMIT" in enforced, "a forwarding helper's argument counts")
        assertTrue("POSTING_RULE_APPROVE" in enforced, "an if-expression argument counts")
        KNOWINGLY_UNENFORCED.values.forEach {
            assertTrue(
                Regex("#\\d+").containsMatchIn(it),
                "each entry points at the issue that closes it: $it",
            )
        }
    }

    @Test
    fun `only an argument of a recognised guard counts, never a mention`() {
        val source =
            """
            // AccountingPermissions.A in a line comment
            /** AccountingPermissions.B in KDoc */
            val list = setOf(AccountingPermissions.C, AccountingPermissions.D)
            val assigned = AccountingPermissions.E
            fun f() {
                log.info("{}", AccountingPermissions.F)
                if (code == AccountingPermissions.G) return
                val text = "AccountingPermissions.H"
                permissions.requireTenantPermission(actor, org, AccountingPermissions.I)
                permissions.requireTenantPermission(
                    actor,
                    org,
                    if (mine) {
                        AccountingPermissions.J
                    } else {
                        AccountingPermissions.K
                    },
                )
                controls.requireBreakGlass(attempt, AccountingPermissions.L)
                move(command, transition, AccountingPermissions.M)
                move(command, AccountingPermissions.N, permissionAlreadyChecked = true)
            }
            """.trimIndent()

        // N is not counted: a `move` told the permission is already checked checks nothing.
        assertEquals(setOf("I", "J", "K", "L"), guardedConstants(source, "Unlisted.kt"))
        assertEquals(setOf("I", "J", "K", "L", "M"), guardedConstants(source, FORWARDER_FILE))
    }

    @Test
    fun `every function that takes a permission code is a listed guard or listed as not one`() {
        val declared =
            accountingSources()
                .flatMap { (file, source) ->
                    PERMISSION_PARAMETER
                        .findAll(KotlinSourceText.codeOnly(source))
                        .map { file to it.groupValues[1] }
                        .toList()
                }.toSet()
        val listed =
            GUARDS.map { it.declaredIn to it.name }.toSet() + NOT_GUARDS

        assertEquals(
            listed,
            declared,
            "a new function taking a permissionCode is either a guard (add it to GUARDS) or " +
                "not one (NOT_GUARDS, with why)",
        )
    }

    /** The code constants of [AccountingPermissions], by constant name. */
    private fun constants(): Map<String, String> =
        AccountingPermissions::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .associate { it.name to it.get(null) as String }

    /** The constant names production accounting code passes to a recognised guard. */
    private fun enforcedConstants(): Set<String> =
        accountingSources()
            .filterKeys { it != DECLARATION }
            .flatMap { (file, source) -> guardedConstants(source, file) }
            .toSet()

    private fun accountingSources(): Map<String, String> =
        Files
            .walk(ACCOUNTING_SOURCES)
            .use { paths -> paths.filter { it.extension == "kt" }.toList() }
            .associate { it.fileName.toString() to it.readText() }

    /** The constants [source] (the file [file]) passes, as an argument, to a guard call. */
    private fun guardedConstants(
        source: String,
        file: String,
    ): Set<String> {
        val code = KotlinSourceText.codeOnly(source)
        return REFERENCE
            .findAll(code)
            .filter { reference ->
                val call = enclosingCall(code, reference.range.first)
                call != null &&
                    !SKIPS_CHECK.containsMatchIn(argumentsOf(code, call.open)) &&
                    GUARDS.any { it.name == call.name && (!it.fileLocal || it.declaredIn == file) }
            }.map { it.groupValues[1] }
            .toSet()
    }

    /** A call: its [name] and the offset of the `(` opening its argument list. */
    private data class Call(
        val name: String,
        val open: Int,
    )

    /** The argument list of the call whose `(` is at [open], without the brackets. */
    private fun argumentsOf(
        code: String,
        open: Int,
    ): String {
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                in OPENERS -> depth++
                in CLOSERS -> if (--depth == 0) return code.substring(open + 1, i)
            }
        }
        return code.substring(open + 1)
    }

    /**
     * The innermost call whose argument list holds [offset], or null.
     *
     * Walks back over balanced brackets. A `{` opening a block or a branch is looked through, so a
     * reference in an `if`/`when` branch inside an argument belongs to the call; an `if`, `when`
     * or `while` condition is not an argument, so a reference there belongs to no call.
     */
    private fun enclosingCall(
        code: String,
        offset: Int,
    ): Call? {
        var depth = 0
        for (i in offset - 1 downTo 0) {
            val c = code[i]
            when {
                c in CLOSERS -> {
                    depth++
                }

                c in OPENERS && depth > 0 -> {
                    depth--
                }

                c == '(' -> {
                    val name = CALL_NAME.find(code.substring(0, i))?.groupValues?.get(1)
                    return name?.takeUnless { it in CONDITIONS }?.let { Call(it, i) }
                }

                c == '[' -> {
                    return null
                }
            }
        }
        return null
    }

    /**
     * A permission guard call: [name], declared in [declaredIn], callable only there if
     * [fileLocal].
     */
    private data class Guard(
        val name: String,
        val declaredIn: String,
        val fileLocal: Boolean = false,
    )

    private companion object {
        val ACCOUNTING_SOURCES: Path = Path.of("src/main/kotlin/com/finaxis/platform/accounting")
        const val DECLARATION = "AccountingPermissions.kt"
        val REFERENCE = Regex("""AccountingPermissions\.([A-Z][A-Z0-9_]*)\b""")
        val PERMISSION_PARAMETER =
            Regex("""\bfun\s+(?:<[^>]*>\s*)?(\w+)\s*\([^)]*\bpermissionCode\s*:\s*String""")
        val CALL_NAME = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*$""")
        val CLOSERS = setOf(')', ']', '}')
        val OPENERS = setOf('(', '[', '{')
        val CONDITIONS = setOf("if", "when", "while")

        /** A `move` told its caller already checked the permission checks nothing itself. */
        val SKIPS_CHECK = Regex("""\bpermissionAlreadyChecked\s*=\s*true\b""")
        const val FORWARDER_FILE = "GlAccountLifecycleService.kt"

        /**
         * The permission guards, discovered from the code: the four methods of
         * [AccountingPermissionGuard], `AccountingControls.requireBreakGlass` (break-glass,
         * recording a refusal `DENIED`), and the two private `move` helpers that pass their
         * `permissionCode` straight to `requireTenantPermission` before anything else. A private
         * helper is a guard only in the file that declares it, so a `move` elsewhere counts for
         * nothing. The last test fails when a function taking a `permissionCode` is in neither
         * this list nor [NOT_GUARDS].
         */
        val GUARDS: List<Guard> =
            listOf(
                Guard("requireTenantPermission", "AccountingPermissionGuard.kt"),
                Guard("requireBreakGlassPermission", "AccountingPermissionGuard.kt"),
                Guard("requireBranchPermission", "AccountingPermissionGuard.kt"),
                Guard("branchVisibility", "AccountingPermissionGuard.kt"),
                Guard("requireBreakGlass", "AccountingControls.kt"),
                Guard("move", FORWARDER_FILE, fileLocal = true),
                Guard("move", "PostingRuleService.kt", fileLocal = true),
            )

        /** Functions that take a `permissionCode` and check nothing, each with why. */
        val NOT_GUARDS: Set<Pair<String, String>> =
            setOf(
                // Builds the DENIED audit row of a refusal, naming the permission it lacked.
                "AccountingAuditCommands.kt" to "denied",
            )

        /**
         * Codes no route or service checks yet, each with why and what will check it. The first
         * route that serves one must check it, and remove its entry here in the same change
         * (`docs/security/accounting-authorization.md`).
         */
        val KNOWINGLY_UNENFORCED: Map<String, String> =
            mapOf(
                // V54 (#445, ADR 0055): the schema and the permissions land first, the run
                // service and its routes (the third pull request of the ADR) check them.
                AccountingPermissions.FX_REVALUATION_VIEW to
                    "#445: the revaluation preview and run routes (ADR 0055, third pull request)",
                AccountingPermissions.FX_REVALUATION_RUN to
                    "#445: the revaluation run service and route (ADR 0055, third pull request)",
            )
    }
}
