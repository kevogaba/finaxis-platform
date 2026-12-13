package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.LedgerCursorProperties
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What a general-ledger page cursor is **for**: the request it was issued to, and so the only
 * request it may be resumed by.
 *
 * Everything here is compared with the resuming request. A cursor lifted from one account's walk
 * and handed to another, or from one actor's to another's, or resumed over a different window,
 * carries a balance that is not that request's, so it is refused rather than honoured.
 */
data class LedgerPageScope(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
)

/**
 * Where a walk resumes: the last row the previous page served, the running balance after it, and
 * the snapshot the previous page was read in.
 *
 * [runningBalance] is **sealed**, never supplied: it is the number the previous page closed at,
 * written by this service and returned by it only if the seal verifies.
 * [accountCurrencyRunningBalance] is the same balance in the account's own currency (ADR 0053
 * decision 10), sealed with it. [recordedThrough] is the
 * `pg_snapshot` of the page that sealed the cursor, **replaced by every page** with its own: the
 * stale-cursor check asks what the ledger recorded since that page read, so a line a later page
 * served is already in the snapshot the following page is compared against.
 */
data class LedgerPageResume(
    val after: LedgerCursor,
    val runningBalance: BigDecimal,
    val accountCurrencyRunningBalance: BigDecimal,
    val recordedThrough: String,
)

/**
 * Seals and opens the **opaque, HMAC-bound** cursor of a general-ledger page (BAL-04).
 *
 * ## Why a cursor and not a carried balance
 *
 * A page's running balance is the previous page's closing balance, and the first design had the
 * caller hand it back. A balance the client supplies is a number the server must believe: it is
 * added to every row of the page, and the page comes back plausible and wrong. Re-deriving it per
 * page would be the cost the carried balance exists to avoid. The cursor therefore carries it,
 * **sealed**: an HMAC-SHA256 over every field, keyed by `finaxis.accounting.ledger-cursor.secret`,
 * so the only balance a page can resume from is one this service wrote, for this actor, this
 * account, this branch and this window, in a cursor that has not expired.
 *
 * It is integrity-protected and **not** confidential: the fields are base64, not encrypted, and
 * hold only what the caller is already entitled to read (a balance and a position in their own
 * report). "Opaque" means a client must not parse it, and a client that tampers with it is refused.
 *
 * ## Format
 *
 * `v1.<payload>.<mac>`, each part base64url without padding; the payload is the fields joined by
 * `|` (none can contain one: identifiers, dates, two plain-string decimals, an epoch second and the
 * snapshot, written by [SnapshotText] in digits, colons and commas). The MAC covers a purpose label
 * as well as the payload, so the same key could not make a token of any other kind verify here.
 *
 * The envelope prefix `v1` is shared with the sub-ledger statement cursor and stays. The ledger's
 * own format version is its **purpose label**, `finaxis.accounting.ledger-cursor.v2` since the
 * own-currency running balance joined the sealed fields (ADR 0053 decision 10): a token sealed
 * under the `v1` label does not verify, and is refused as invalid, never as stale.
 *
 * ## Size
 *
 * The snapshot lists every transaction in flight **in the whole database**, so a token grows with
 * write concurrency and not with the report. [SnapshotText] writes each id as its distance from
 * the one before it, about three characters instead of eleven, and [MAXIMUM_TOKEN_LENGTH] leaves
 * room for roughly nine hundred of them, above any `max_connections` a deployment runs. [seal]
 * refuses to return a token [open] would refuse for its length, so a walk fails on the page that
 * could not be sealed and never on the next one with a cursor that was genuine when it was issued.
 *
 * Every refusal is the same [PostingErrorCodes.REPORT_CURSOR_INVALID] with a fixed message that
 * echoes nothing of the token, and the MAC is compared in constant time.
 *
 * ## The one sealing implementation
 *
 * [sealFields] and [openFields] are the sealing itself, keyed by a purpose label; [seal] and [open]
 * are the ledger's fields over them, and the sub-ledger statement walk's
 * `SubledgerStatementCursors` is the other user (#396), so both cursors share this key, lifetime,
 * format and cap, and neither's token verifies as the other's.
 */
@Component
class LedgerPageCursors(
    private val properties: LedgerCursorProperties,
    private val clock: Clock,
) {
    /** The token a page hands back so the walk can resume at [resume], for [scope] only. */
    fun seal(
        scope: LedgerPageScope,
        resume: LedgerPageResume,
    ): String {
        require(SNAPSHOT.matches(resume.recordedThrough)) { "not a pg_snapshot token" }
        return sealFields(
            PURPOSE,
            listOf(
                scope.organisationId.toString(),
                scope.actorId.toString(),
                scope.accountId.toString(),
                scope.branchId?.toString() ?: NO_BRANCH,
                scope.fromDate.toString(),
                scope.toDate.toString(),
                resume.after.postingDate.toString(),
                resume.after.lineId.toString(),
                resume.runningBalance.toPlainString(),
                resume.accountCurrencyRunningBalance.toPlainString(),
            ),
            SnapshotText.compact(resume.recordedThrough),
        )
    }

    /**
     * The position a sealed [token] resumes at, if it is genuine, current and [scope]'s own.
     *
     * @throws InvalidOperationException with [PostingErrorCodes.REPORT_CURSOR_INVALID] otherwise
     */
    fun open(
        token: String,
        scope: LedgerPageScope,
    ): LedgerPageResume =
        openFields(PURPOSE, token, LEDGER_FIELDS)?.let { resumeOf(it, scope) }
            ?: throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_CURSOR_INVALID,
                safeDetail =
                    "This cursor was not issued for this ledger walk, or it has expired; " +
                        "restart from the first page.",
            )

    /**
     * Seals [fields] and a [tail] after the expiry, under [purpose]: the one sealing
     * implementation, shared by the general-ledger page cursor and the sub-ledger statement cursor
     * (#396), so both use one key (`finaxis.accounting.ledger-cursor.secret`), one lifetime, one
     * format and one length cap. A different [purpose] makes a token of one kind fail to verify as
     * the other. No field may contain `|`; a caller encodes free text first.
     */
    fun sealFields(
        purpose: String,
        fields: List<String>,
        tail: String,
    ): String {
        require((fields + tail).none { SEPARATOR in it }) { "a cursor field may not contain |" }
        val expiresAt = clock.instant().plus(properties.ttl).epochSecond
        val payload = (fields + expiresAt.toString() + tail).joinToString(SEPARATOR)
        val encoded = encoder.encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val token = "$VERSION.$encoded.${mac(purpose, encoded)}"
        check(token.length <= MAXIMUM_TOKEN_LENGTH) {
            "A ledger cursor of ${token.length} characters is longer than the " +
                "$MAXIMUM_TOKEN_LENGTH that open() accepts."
        }
        return token
    }

    /**
     * The [fieldCount] fields and the tail [sealFields] sealed under [purpose], or null when
     * [token] is malformed, too long, forged, of another purpose or expired. The expiry is checked
     * here and not returned.
     */
    fun openFields(
        purpose: String,
        token: String,
        fieldCount: Int,
    ): List<String>? {
        val parts = token.split(".")
        val wellFormed =
            token.length <= MAXIMUM_TOKEN_LENGTH && parts.size == TOKEN_PARTS && parts[0] == VERSION
        val genuine =
            wellFormed &&
                MessageDigest.isEqual(
                    mac(purpose, parts[1]).toByteArray(),
                    parts[TOKEN_MAC].toByteArray(),
                )
        if (!genuine) {
            return null
        }
        return runCatching {
            val fields = String(decoder.decode(parts[1]), StandardCharsets.UTF_8).split(SEPARATOR)
            val current = { expiresAt: String -> clock.instant().epochSecond <= expiresAt.toLong() }
            fields
                .takeIf { it.size == fieldCount + 2 && current(it[fieldCount]) }
                ?.let { it.take(fieldCount) + it.last() }
        }.getOrNull()
    }

    /**
     * [watermark] as one cursor field: a `pg_snapshot` compacted as the ledger's own is, any other
     * provider-defined text base64url-encoded, so it can hold anything and still never a `|`.
     *
     * The watermark is the provider's, opaque here: it is compacted only when the compact form
     * expands back to exactly the same text, so one that merely looks like a snapshot (a leading
     * zero, a descending or empty in-flight entry, an id past 64 bits) is carried as text, and
     * [watermarkOf] gives back what the provider minted for every well-formed string. Text is
     * carried as UTF-8, so an ill-formed string (an unpaired UTF-16 surrogate, which UTF-8 cannot
     * encode) comes back with each unpaired surrogate replaced by `?`, the JDK encoder's
     * replacement; no provider mints one, and a watermark is compared, never parsed. It never
     * throws.
     */
    fun watermarkField(watermark: String): String {
        val compact =
            watermark
                .takeIf { SNAPSHOT.matches(it) }
                ?.let { runCatching { SnapshotText.compact(it) }.getOrNull() }
                ?.takeIf { runCatching { SnapshotText.expand(it) }.getOrNull() == watermark }
        return if (compact != null) {
            SNAPSHOT_MARK + compact
        } else {
            TEXT_MARK + encoder.encodeToString(watermark.toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** The watermark [watermarkField] wrote. */
    fun watermarkOf(field: String): String =
        if (field.startsWith(SNAPSHOT_MARK)) {
            SnapshotText.expand(field.drop(1))
        } else {
            String(decoder.decode(field.drop(1)), StandardCharsets.UTF_8)
        }

    /** The sealed fields as a resume, or null when they are another scope's. */
    private fun resumeOf(
        fields: List<String>,
        scope: LedgerPageScope,
    ): LedgerPageResume? =
        runCatching {
            LedgerPageResume(
                after = LedgerCursor(LocalDate.parse(fields[DATE]), UUID.fromString(fields[LINE])),
                runningBalance = BigDecimal(fields[BALANCE]),
                accountCurrencyRunningBalance = BigDecimal(fields[ACCOUNT_CURRENCY_BALANCE]),
                recordedThrough = SnapshotText.expand(fields[LEDGER_FIELDS]),
            ).takeIf { scopeOf(fields) == scope }
        }.getOrNull()

    private fun scopeOf(fields: List<String>) =
        LedgerPageScope(
            organisationId = UUID.fromString(fields[ORGANISATION]),
            actorId = UUID.fromString(fields[ACTOR]),
            accountId = UUID.fromString(fields[ACCOUNT]),
            branchId = fields[BRANCH].takeUnless { it == NO_BRANCH }?.let(UUID::fromString),
            fromDate = LocalDate.parse(fields[FROM]),
            toDate = LocalDate.parse(fields[TO]),
        )

    private fun mac(
        purpose: String,
        encoded: String,
    ): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(properties.secret.toByteArray(StandardCharsets.UTF_8), ALGORITHM))
        return encoder.encodeToString(
            mac.doFinal("$purpose.$encoded".toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private companion object {
        const val VERSION = "v1"
        const val PURPOSE = "finaxis.accounting.ledger-cursor.v2"
        const val ALGORITHM = "HmacSHA256"
        const val SEPARATOR = "|"
        const val NO_BRANCH = "-"
        const val SNAPSHOT_MARK = "p"
        const val TEXT_MARK = "t"
        const val TOKEN_PARTS = 3
        const val TOKEN_MAC = 2

        /**
         * What [open] reads at most, and so what [seal] may return: about 450 characters of fixed
         * fields and seal, and about three for each transaction in flight (see [SnapshotText]).
         * It stays under a servlet container's default 8 KB request-line limit, the cursor being
         * a query parameter.
         */
        const val MAXIMUM_TOKEN_LENGTH = 4096

        const val ORGANISATION = 0
        const val ACTOR = 1
        const val ACCOUNT = 2
        const val BRANCH = 3
        const val FROM = 4
        const val TO = 5
        const val DATE = 6
        const val LINE = 7
        const val BALANCE = 8
        const val ACCOUNT_CURRENCY_BALANCE = 9
        const val LEDGER_FIELDS = 10

        /**
         * `xmin:xmax:xip,xip,...`: digits, colons and commas, as `pg_current_snapshot()` prints.
         */
        val SNAPSHOT = Regex("[0-9]+:[0-9]+:[0-9,]*")

        val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        val decoder: Base64.Decoder = Base64.getUrlDecoder()
    }
}

/**
 * A `pg_snapshot` text, written compactly into a cursor and read back as PostgreSQL printed it.
 *
 * `xmin:xmax:xip,xip,...` names every transaction in flight when the snapshot was taken, one full
 * 64-bit id each, ascending. Because they are ascending and taken at one moment, they lie close
 * together: each is written here as its distance from the one before it (the first from `xmin`),
 * in base 36, which costs a few characters where the id itself costs eleven. The meaning is
 * unchanged, so the stale-cursor check still compares a line's inserting transaction with exactly
 * the snapshot the previous page read in.
 */
private object SnapshotText {
    private const val RADIX = 36
    private const val DECIMAL = 10

    /** [snapshot] with each in-flight id replaced by its distance from the one before it. */
    fun compact(snapshot: String): String {
        val (xmin, xmax, inFlight) = snapshot.split(":")
        var previous = xmin.toULong()
        val distances =
            ids(inFlight, DECIMAL).map { id ->
                require(id >= previous) { "not an ascending pg_snapshot token" }
                (id - previous).toString(RADIX).also { previous = id }
            }
        return "$xmin:$xmax:${distances.joinToString(",")}"
    }

    /** The `pg_snapshot` text [compact] was given. */
    fun expand(compact: String): String {
        val (xmin, xmax, distances) = compact.split(":")
        var previous = xmin.toULong()
        val inFlight =
            ids(distances, RADIX).map { distance ->
                (previous + distance).also { previous = it }.toString()
            }
        return "$xmin:$xmax:${inFlight.joinToString(",")}"
    }

    private fun ids(
        list: String,
        radix: Int,
    ): List<ULong> = if (list.isEmpty()) emptyList() else list.split(",").map { it.toULong(radix) }
}
