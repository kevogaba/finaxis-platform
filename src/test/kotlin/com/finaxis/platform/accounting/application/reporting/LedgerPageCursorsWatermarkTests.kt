package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.config.LedgerCursorProperties
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A provider's watermark comes back from a sealed cursor exactly as the provider minted it (#396).
 *
 * The watermark is opaque to the sealer: a `pg_snapshot` is compacted only when the compact form
 * expands back to the same text, and anything else is carried as text, so a value that merely
 * looks like a snapshot (a leading zero, a descending in-flight list) is neither altered nor a 500.
 * The guarantee is for well-formed strings: text travels as UTF-8, which has no encoding for an
 * unpaired surrogate, so the JDK encoder replaces one with `?`.
 */
class LedgerPageCursorsWatermarkTests {
    private val cursors =
        LedgerPageCursors(
            LedgerCursorProperties(secret = SECRET),
            Clock.fixed(Instant.parse("2026-08-10T09:00:00Z"), ZoneOffset.UTC),
        )

    @ParameterizedTest
    @ValueSource(
        strings = [
            "1:9:05",
            "1:9:7,5",
            "5:5:",
            "",
            "0005:9:",
            "1:9:5,,6",
            "99999999999999999999999:1:",
            "provider-α:β|γ",
            "4294968063:4294968065:4294968063",
        ],
    )
    fun `a well-formed provider watermark round-trips through seal and open unchanged`(
        watermark: String,
    ) {
        val token = cursors.sealFields(PURPOSE, listOf(cursors.watermarkField(watermark)), "t")

        val opened = checkNotNull(cursors.openFields(PURPOSE, token, 1))

        assertEquals(watermark, cursors.watermarkOf(opened.first()))
    }

    @Test
    fun `an unpaired surrogate cannot travel as UTF-8 and comes back as the replacement`() {
        assertEquals("a?b", cursors.watermarkOf(cursors.watermarkField("a\uD800b")))
    }

    @Test
    fun `a genuine pg_snapshot is still compacted, as the ledger's own is`() {
        val snapshot = "4294968063:4294968090:4294968063,4294968070,4294968089"

        val field = cursors.watermarkField(snapshot)

        assertTrue(field.startsWith("p") && field.length < snapshot.length, field)
        assertEquals(snapshot, cursors.watermarkOf(field))
    }

    private companion object {
        const val SECRET = "unit-test-ledger-cursor-secret-of-at-least-32-characters"
        const val PURPOSE = "finaxis.test.watermark.v1"
    }
}
