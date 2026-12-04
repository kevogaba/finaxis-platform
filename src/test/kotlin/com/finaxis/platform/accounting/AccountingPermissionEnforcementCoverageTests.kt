package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.domain.AccountingPermissions
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readLines
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every accounting permission code is checked somewhere, or is knowingly not yet (#398).
 *
 * A permission nothing checks is worse than none: an administrator who grants or withholds it
 * believes they have decided something. `accounting_report.export` is that code today - seeded by
 * `V5`, granted to the administrators, and checked by no route or service, because no export route
 * exists yet. So the catalogue is held to a rule: each code in [AccountingPermissions] is either
 * named by production accounting code outside its own declaration (a call to a permission guard,
 * which is the only thing these constants are referenced for), or listed in [KNOWINGLY_UNENFORCED]
 * with the reason and the issue that will enforce it. The test fails both ways: a new code with
 * neither, and an allow-listed code that has gained a check (so its entry is removed, and the
 * allow-list never outlives the gap it records).
 *
 * The scan is of the source text, because the constants are `const val` and inlined, so the
 * compiled classes carry the string, not a reference to the constant. Comment lines are skipped,
 * so KDoc that merely names a code is not mistaken for a check.
 */
class AccountingPermissionEnforcementCoverageTests {
    @Test
    fun `every accounting permission is enforced or knowingly listed as not yet enforced`() {
        val unenforced = constants().filterKeys { it !in referencedConstants() }.values.toSet()

        assertEquals(
            KNOWINGLY_UNENFORCED.keys,
            unenforced,
            "a code nothing checks must be listed with its reason and issue, and a listed code " +
                "that has gained a check must be removed from the list",
        )
    }

    @Test
    fun `the scan sees the codes it should, so it cannot pass by reading nothing`() {
        val constants = constants()
        val referenced = referencedConstants()

        assertEquals(AccountingPermissions.ALL, constants.values.toSet())
        assertTrue("JOURNAL_REVERSE" in referenced, "a known check is found: $referenced")
        assertTrue("ACCOUNTING_REPORT_EXPORT" !in referenced, "the known gap is a gap")
        KNOWINGLY_UNENFORCED.values.forEach {
            assertTrue("#52" in it, "each entry points at the issue that closes it: $it")
        }
    }

    /** The code constants of [AccountingPermissions], by constant name. */
    private fun constants(): Map<String, String> =
        AccountingPermissions::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .associate { it.name to it.get(null) as String }

    /** The constant names production accounting code refers to outside their declaration. */
    private fun referencedConstants(): Set<String> =
        Files
            .walk(ACCOUNTING_SOURCES)
            .use { paths ->
                paths
                    .filter { it.extension == "kt" && it.fileName.toString() != DECLARATION }
                    .toList()
            }.flatMap { file ->
                file
                    .readLines()
                    .map { it.trim() }
                    .filterNot { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") }
                    .flatMap { line -> REFERENCE.findAll(line).map { it.groupValues[1] }.toList() }
            }.toSet()

    private companion object {
        val ACCOUNTING_SOURCES: Path = Path.of("src/main/kotlin/com/finaxis/platform/accounting")
        const val DECLARATION = "AccountingPermissions.kt"
        val REFERENCE = Regex("""AccountingPermissions\.([A-Z][A-Z0-9_]*)\b""")

        /**
         * Codes no route or service checks yet, each with why and what will check it. The first
         * route that serves one must check it, and remove its entry here in the same change
         * (`docs/security/accounting-authorization.md`).
         */
        val KNOWINGLY_UNENFORCED: Map<String, String> =
            mapOf(
                AccountingPermissions.ACCOUNTING_REPORT_EXPORT to
                    "No export route exists; the first one (#52, the accounting REST surface) " +
                    "checks accounting_report.export, which accounting_report.view does not imply.",
            )
    }
}
