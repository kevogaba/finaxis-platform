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
 * written by this service and returned by it only if the seal verifies. [recordedThrough] is the
 * `pg_snapshot` of the page that sealed the cursor, **replaced by every page** with its own: the
 * stale-cursor check asks what the ledger recorded since that page read, so a line a later page
 * served is already in the snapshot the following page is compared against.
 */
data class LedgerPageResume(
    val after: LedgerCursor,
    val runningBalance: BigDecimal,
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
 * `|` (none can contain one: identifiers, dates, a plain-string decimal, an epoch second and the
 * snapshot, written by [SnapshotText] in digits, colons and commas). The MAC covers a purpose label
 * as well as the payload, so the same key could not make a token of any other kind verify here.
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
        val expiresAt = clock.instant().plus(properties.ttl).epochSecond
        val payload =
            listOf(
                scope.organisationId,
                scope.actorId,
                scope.accountId,
                scope.branchId ?: NO_BRANCH,
                scope.fromDate,
                scope.toDate,
                resume.after.postingDate,
                resume.after.lineId,
                resume.runningBalance.toPlainString(),
                expiresAt,
                SnapshotText.compact(resume.recordedThrough),
            ).joinToString(SEPARATOR)
        val encoded = encoder.encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val token = "$VERSION.$encoded.${mac(encoded)}"
        check(token.length <= MAXIMUM_TOKEN_LENGTH) {
            "A ledger cursor of ${token.length} characters is longer than the " +
                "$MAXIMUM_TOKEN_LENGTH that open() accepts."
        }
        return token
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
        parse(token, scope) ?: throw InvalidOperationException(
            code = PostingErrorCodes.REPORT_CURSOR_INVALID,
            safeDetail =
                "This cursor was not issued for this ledger walk, or it has expired; " +
                    "restart from the first page.",
        )

    private fun parse(
        token: String,
        scope: LedgerPageScope,
    ): LedgerPageResume? {
        val parts = token.split(".")
        val wellFormed =
            token.length <= MAXIMUM_TOKEN_LENGTH && parts.size == TOKEN_PARTS && parts[0] == VERSION
        val genuine =
            wellFormed &&
                MessageDigest.isEqual(mac(parts[1]).toByteArray(), parts[TOKEN_MAC].toByteArray())
        return if (genuine) runCatching { resumeOf(parts[1], scope) }.getOrNull() else null
    }

    /** The sealed fields as a resume, or null when they are another scope's or have expired. */
    private fun resumeOf(
        encoded: String,
        scope: LedgerPageScope,
    ): LedgerPageResume? {
        val fields = String(decoder.decode(encoded), StandardCharsets.UTF_8).split(SEPARATOR)
        val sealedFor =
            fields.takeIf { it.size == FIELD_COUNT }?.let { scopeOf(it) }
        val current = clock.instant().epochSecond <= fields[EXPIRES_AT].toLong()
        return if (sealedFor == scope && current) {
            LedgerPageResume(
                after = LedgerCursor(LocalDate.parse(fields[DATE]), UUID.fromString(fields[LINE])),
                runningBalance = BigDecimal(fields[BALANCE]),
                recordedThrough = SnapshotText.expand(fields[SNAPSHOT_FIELD]),
            )
        } else {
            null
        }
    }

    private fun scopeOf(fields: List<String>) =
        LedgerPageScope(
            organisationId = UUID.fromString(fields[ORGANISATION]),
            actorId = UUID.fromString(fields[ACTOR]),
            accountId = UUID.fromString(fields[ACCOUNT]),
            branchId = fields[BRANCH].takeUnless { it == NO_BRANCH }?.let(UUID::fromString),
            fromDate = LocalDate.parse(fields[FROM]),
            toDate = LocalDate.parse(fields[TO]),
        )

    private fun mac(encoded: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(properties.secret.toByteArray(StandardCharsets.UTF_8), ALGORITHM))
        return encoder.encodeToString(
            mac.doFinal("$PURPOSE.$encoded".toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private companion object {
        const val VERSION = "v1"
        const val PURPOSE = "finaxis.accounting.ledger-cursor.v1"
        const val ALGORITHM = "HmacSHA256"
        const val SEPARATOR = "|"
        const val NO_BRANCH = "-"
        const val TOKEN_PARTS = 3
        const val TOKEN_MAC = 2

        /**
         * What [open] reads at most, and so what [seal] may return: about 420 characters of fixed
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
        const val EXPIRES_AT = 9
        const val SNAPSHOT_FIELD = 10
        const val FIELD_COUNT = 11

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
