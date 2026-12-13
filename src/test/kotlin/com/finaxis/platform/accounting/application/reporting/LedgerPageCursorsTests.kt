package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.LedgerCursorProperties
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The cursor of a general-ledger page is sealed, opaque and bound to the walk it was issued for
 * (BAL-04).
 *
 * The running balance a page continues from used to be supplied by the caller, which is a number
 * the server had to believe. Now the only way to resume is a token this service wrote, so each test
 * below is an attempt to resume from something it did not write, and every one must be refused the
 * same way, with nothing of the token echoed back.
 */
class LedgerPageCursorsTests {
    private val clock = MutableClock(Instant.parse("2026-08-10T09:00:00Z"))
    private val cursors = LedgerPageCursors(properties(SECRET), clock)
    private val scope =
        LedgerPageScope(
            organisationId = UUID.randomUUID(),
            actorId = UUID.randomUUID(),
            accountId = UUID.randomUUID(),
            branchId = UUID.randomUUID(),
            fromDate = LocalDate.of(2026, 8, 1),
            toDate = LocalDate.of(2026, 8, 31),
        )
    private val resume =
        LedgerPageResume(
            after = LedgerCursor(LocalDate.of(2026, 8, 12), UUID.randomUUID()),
            runningBalance = BigDecimal("-1234.560000"),
            accountCurrencyRunningBalance = BigDecimal("-9.500000"),
            recordedThrough = "4294968063:4294968065:4294968063",
        )

    @Test
    fun `a cursor resumes exactly where it was sealed`() {
        val token = cursors.seal(scope, resume)

        assertEquals(resume, cursors.open(token, scope))
        assertEquals(
            0,
            BigDecimal("-1234.560000").compareTo(cursors.open(token, scope).runningBalance),
        )
        assertEquals(
            resume.copy(),
            cursors.open(
                cursors.seal(scope.copy(branchId = null), resume),
                scope.copy(branchId = null),
            ),
            "a tenant-wide walk, with no branch, seals and opens too",
        )
    }

    @Test
    fun `a cursor is a three-part token a client has no reason to parse`() {
        val token = cursors.seal(scope, resume)

        assertEquals(3, token.split(".").size)
        assertTrue(token.startsWith("v1."))
        assertFalse("1234.56" in token, "the balance is not readable in the token as text")
    }

    @Test
    fun `a balance the client rewrites is refused even with the original seal`() {
        val (version, payload, mac) = cursors.seal(scope, resume).split(".")
        val fields = String(decode(payload), StandardCharsets.UTF_8).split("|").toMutableList()
        fields[BALANCE_FIELD] = "1.000000"
        val rewritten = encode(fields.joinToString("|"))

        assertRefused { cursors.open("$version.$rewritten.$mac", scope) }
    }

    @Test
    fun `the own-currency balance a client rewrites is refused even with the original seal`() {
        val (version, payload, mac) = cursors.seal(scope, resume).split(".")
        val fields = String(decode(payload), StandardCharsets.UTF_8).split("|").toMutableList()
        assertEquals("-9.500000", fields[ACCOUNT_CURRENCY_BALANCE_FIELD])
        fields[ACCOUNT_CURRENCY_BALANCE_FIELD] = "1.000000"
        val rewritten = encode(fields.joinToString("|"))

        assertRefused { cursors.open("$version.$rewritten.$mac", scope) }
    }

    @Test
    fun `a cursor of the v1 ledger format is refused as invalid, not stale`() {
        // What the previous release sealed: nine fields under the v1 purpose label, the envelope
        // prefix the sub-ledger statement cursor still shares.
        val old =
            cursors.sealFields(
                V1_PURPOSE,
                currentFields().dropLast(1),
                COMPACT_SNAPSHOT,
            )

        assertTrue(old.startsWith("v1."), "the envelope is unchanged")
        assertRefused("a v1 ledger cursor") { cursors.open(old, scope) }
    }

    @Test
    fun `the purpose label alone refuses a cursor sealed under the v1 label`() {
        // Every field of today's format, under the old label: only the purpose can refuse it.
        val relabelled =
            cursors.sealFields(
                V1_PURPOSE,
                currentFields(),
                COMPACT_SNAPSHOT,
            )

        assertRefused("a full-format token under the v1 label") { cursors.open(relabelled, scope) }
    }

    @Test
    fun `a seal that has been altered is refused`() {
        val token = cursors.seal(scope, resume)
        val flipped = token.dropLast(1) + (if (token.last() == 'A') 'B' else 'A')

        assertRefused { cursors.open(flipped, scope) }
    }

    @Test
    fun `a cursor sealed with another key is refused, so a forger needs the secret`() {
        val forged = LedgerPageCursors(properties(OTHER_SECRET), clock).seal(scope, resume)

        assertRefused { cursors.open(forged, scope) }
    }

    @Test
    fun `a cursor resumes only the walk it was issued for`() {
        val token = cursors.seal(scope, resume)
        val others =
            mapOf(
                "another organisation" to scope.copy(organisationId = UUID.randomUUID()),
                "another actor" to scope.copy(actorId = UUID.randomUUID()),
                "another account" to scope.copy(accountId = UUID.randomUUID()),
                "another branch" to scope.copy(branchId = UUID.randomUUID()),
                "no branch" to scope.copy(branchId = null),
                "another start" to scope.copy(fromDate = scope.fromDate.plusDays(1)),
                "another end" to scope.copy(toDate = scope.toDate.minusDays(1)),
            )

        others.forEach { (what, other) ->
            assertRefused("a cursor offered for $what") { cursors.open(token, other) }
        }
    }

    @Test
    fun `a cursor expires after its lifetime and not before`() {
        val token = cursors.seal(scope, resume)

        clock.advance(LedgerCursorProperties.DEFAULT_TTL)
        assertEquals(resume, cursors.open(token, scope), "still valid on its last second")

        clock.advance(Duration.ofSeconds(1))
        assertRefused { cursors.open(token, scope) }
    }

    @Test
    fun `malformed tokens are refused with the same code and echo nothing`() {
        val token = cursors.seal(scope, resume)
        val garbage =
            listOf(
                "",
                ".",
                "..",
                "v1..",
                "v2.${token.substringAfter('.')}",
                token.substringBeforeLast("."),
                "$token.extra",
                "x".repeat(MAXIMUM_LENGTH_PLUS),
            )

        garbage.forEach { bad ->
            val failure =
                assertRefused("the token '${bad.take(TRUNCATED)}'") { cursors.open(bad, scope) }
            assertFalse(
                bad.length > TRUNCATED / 2 && failure.safeDetail.contains(bad.take(TRUNCATED)),
                "the refusal never repeats what it was given",
            )
        }
    }

    @Test
    fun `a cursor sealed while many transactions are in flight still resumes`() {
        // The snapshot lists every transaction in flight in the whole database, one id each. Sixty
        // four ten-digit ids made a token longer than open() accepted, so the walk could not go
        // past its first page under write load even with a genuine, current cursor.
        listOf(0, 1, 64, 600).forEach { inFlight ->
            val busy = resume.copy(recordedThrough = snapshot(inFlight, SPACING))

            assertEquals(
                busy,
                cursors.open(cursors.seal(scope, busy), scope),
                "$inFlight in flight",
            )
        }
    }

    @Test
    fun `a snapshot that cannot fit is refused when sealed, not on the next page`() {
        val tooBusy = resume.copy(recordedThrough = snapshot(IMPOSSIBLE_IN_FLIGHT, SPACING))

        assertFailsWith<IllegalStateException> { cursors.seal(scope, tooBusy) }
    }

    @Test
    fun `a snapshot whose in-flight ids do not ascend cannot be sealed`() {
        assertFailsWith<IllegalArgumentException> {
            cursors.seal(scope, resume.copy(recordedThrough = "10:20:15,12"))
        }
    }

    @Test
    fun `a snapshot whose in-flight list is malformed cannot be sealed`() {
        // Kept flat on purpose: the shape is checked by a regex that must not recurse once per id,
        // which a snapshot of thousands would overflow the stack of.
        listOf("1:2:3,,4", "1:2:,3", "1:2:3,").forEach { malformed ->
            assertFailsWith<IllegalArgumentException>(malformed) {
                cursors.seal(scope, resume.copy(recordedThrough = malformed))
            }
        }
    }

    @Test
    fun `only a pg_snapshot token can be sealed in`() {
        assertFailsWith<IllegalArgumentException> {
            cursors.seal(scope, resume.copy(recordedThrough = "1|2|3"))
        }
    }

    /** A `pg_snapshot` text with [inFlight] ten-digit ids, [spacing] apart. */
    private fun snapshot(
        inFlight: Int,
        spacing: Int,
    ): String {
        val first = 4_294_968_063L
        val ids = (0 until inFlight).map { first + it * spacing }
        return "$first:${first + inFlight * spacing + 2}:${ids.joinToString(",")}"
    }

    /** The ten fields [LedgerPageCursors.seal] writes, in its order. */
    private fun currentFields() =
        listOf(
            scope.organisationId.toString(),
            scope.actorId.toString(),
            scope.accountId.toString(),
            scope.branchId.toString(),
            scope.fromDate.toString(),
            scope.toDate.toString(),
            resume.after.postingDate.toString(),
            resume.after.lineId.toString(),
            resume.runningBalance.toPlainString(),
            resume.accountCurrencyRunningBalance.toPlainString(),
        )

    private fun assertRefused(
        what: String = "the cursor",
        open: () -> Unit,
    ): InvalidOperationException {
        val failure = assertFailsWith<InvalidOperationException>(what) { open() }
        assertEquals(PostingErrorCodes.REPORT_CURSOR_INVALID, failure.code, what)
        return failure
    }

    private fun properties(secret: String) = LedgerCursorProperties(secret = secret)

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())

    private fun decode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)

    /**
     * A clock a test moves, as the lifetime of a cursor is the one thing here that depends on it.
     */
    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val SECRET = "unit-test-ledger-cursor-secret-of-at-least-32-characters"
        const val OTHER_SECRET = "another-unit-test-ledger-cursor-secret-of-32-plus-characters"
        const val V1_PURPOSE = "finaxis.accounting.ledger-cursor.v1"

        // `resume.recordedThrough` as the cursor stores it: each in-flight id as its distance.
        const val COMPACT_SNAPSHOT = "4294968063:4294968065:0"
        const val BALANCE_FIELD = 8
        const val ACCOUNT_CURRENCY_BALANCE_FIELD = 9
        const val MAXIMUM_LENGTH_PLUS = 5000
        const val SPACING = 7
        const val IMPOSSIBLE_IN_FLIGHT = 5000
        const val TRUNCATED = 24
    }
}
