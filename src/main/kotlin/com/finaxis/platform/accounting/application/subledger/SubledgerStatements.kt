package com.finaxis.platform.accounting.application.subledger

import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.SubledgerStatementQuery
import com.finaxis.platform.accounting.application.reporting.LedgerPageCursors
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/**
 * A statement request as a caller makes it: one position, one closed window, one page, and the
 * sealed [pageToken] of the previous page or none (#396).
 *
 * There is **no balance and no keyset cursor here**, on purpose. A page's running balance is the
 * previous page's closing balance, and a balance the caller hands back is a number the statement
 * would have to believe: it is added to every movement of the page, which then comes back
 * plausible and wrong. The previous page's position, its closing balance and the snapshot it
 * read in travel only inside [pageToken], sealed by [SubledgerStatementCursors], so the only place
 * a walk can resume from is one this module wrote for exactly this actor, position, branch and
 * window. [actorId] is the caller's, never a body field: a token issued to one actor is refused
 * for another, as the general ledger's cursor is (ADR 0051 decision 11).
 */
data class SubledgerStatementRequest(
    val actorId: UUID,
    val position: SubledgerPosition,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val branchId: UUID? = null,
    val pageToken: String? = null,
    val pageSize: Int? = null,
)

/** What a statement page token is for: the walk it was issued to, the only one it resumes. */
data class SubledgerStatementScope(
    val actorId: UUID,
    val position: SubledgerPosition,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
)

/**
 * Where a statement walk resumes: the last movement the previous page served ([after], whose own
 * `recordedThrough` is not used), the balance after it, and the watermark the previous page read
 * in.
 *
 * [recordedThrough] is **replaced by every page** with its own, as the general ledger's cursor is
 * (#384): the stale check asks what the ledger recorded behind the cursor since that page read, so
 * a movement a later page served is already in the watermark the following page is checked against.
 */
data class SubledgerStatementResume(
    val after: SubledgerStatementCursor,
    val runningBalance: BigDecimal,
    val recordedThrough: String,
)

/**
 * Seals and opens a statement page token (#396): the general ledger's sealed cursor
 * ([LedgerPageCursors], BAL-04), under a purpose of its own.
 *
 * One sealing implementation and one key (`finaxis.accounting.ledger-cursor.secret`), lifetime and
 * 4,096-character cap; the purpose label differs, so a ledger token never opens as a statement
 * token or the reverse. The owner module and reference are base64url-encoded, because a reference
 * is a product's free text and could contain the separator. Every refusal is
 * [StatementWindowPolicy.CURSOR_INVALID] with a fixed message that echoes nothing of the token.
 */
@Component
class SubledgerStatementCursors(
    private val sealer: LedgerPageCursors,
) {
    /** The token a page hands back so the walk can resume at [resume], for [scope] only. */
    fun seal(
        scope: SubledgerStatementScope,
        resume: SubledgerStatementResume,
    ): String =
        sealer.sealFields(
            PURPOSE,
            scopeFields(scope) +
                listOf(
                    resume.after.postingDate.toString(),
                    resume.after.movementId.toString(),
                    resume.runningBalance.toPlainString(),
                ),
            sealer.watermarkField(resume.recordedThrough),
        )

    /**
     * The position a sealed [token] resumes at, if it is genuine, current and [scope]'s own.
     *
     * @throws InvalidOperationException with [StatementWindowPolicy.CURSOR_INVALID] otherwise
     */
    fun open(
        token: String,
        scope: SubledgerStatementScope,
    ): SubledgerStatementResume =
        sealer
            .openFields(PURPOSE, token, FIELDS)
            ?.takeIf { it.take(SCOPE_FIELDS) == scopeFields(scope) }
            ?.let {
                SubledgerStatementResume(
                    after =
                        SubledgerStatementCursor(
                            LocalDate.parse(it[SCOPE_FIELDS]),
                            UUID.fromString(it[SCOPE_FIELDS + 1]),
                        ),
                    runningBalance = BigDecimal(it[SCOPE_FIELDS + 2]),
                    recordedThrough = sealer.watermarkOf(it[FIELDS]),
                )
            } ?: throw InvalidOperationException(
            code = StatementWindowPolicy.CURSOR_INVALID,
            safeDetail =
                "This page token was not issued for this statement walk, or it has expired; " +
                    "restart from the first page.",
        )

    private fun scopeFields(scope: SubledgerStatementScope): List<String> =
        listOf(
            scope.position.organisationId.toString(),
            scope.actorId.toString(),
            text(scope.position.ownerModule),
            scope.position.kind.name,
            text(scope.position.reference),
            scope.branchId?.toString() ?: NO_BRANCH,
            scope.fromDate.toString(),
            scope.toDate.toString(),
        )

    private fun text(value: String): String =
        encoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    private companion object {
        const val PURPOSE = "finaxis.accounting.statement-cursor.v2"
        const val NO_BRANCH = "-"
        const val SCOPE_FIELDS = 8
        const val FIELDS = SCOPE_FIELDS + 3
    }
}

/**
 * One page of a subsidiary-ledger statement: what the position started from, what moved, and what
 * it ended at.
 *
 * [openingSigned] is the balance at the close of the day before [fromDate]; [closingSigned] is that
 * plus every movement on the page. On a walk through a long window, the closing balance of one page
 * is the opening balance of the next: it travels sealed inside [nextPageToken] (#396), so a caller
 * never needs a second as-of read and can never supply the balance itself.
 *
 * Both are signed in the general ledger's convention — debits positive, credits negative — so a
 * statement's closing balance is directly comparable with the control account it rolls into.
 */
data class SubledgerStatement(
    val position: SubledgerPosition,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val openingSigned: BigDecimal,
    val movements: List<SubledgerMovement>,
    val closingSigned: BigDecimal,
    val nextPageToken: String?,
) {
    /**
     * True when the arithmetic holds: opening plus the page's movements is the closing balance.
     *
     * Kept as a property rather than left to the caller because it is the one thing a statement
     * must never get wrong, and because it makes the obligation checkable in a product module's own
     * tests without reaching for the assembler's internals.
     */
    val consistent: Boolean
        get() =
            movements
                .fold(openingSigned) { running, movement -> running.add(movement.signedAmount) }
                .compareTo(closingSigned) == 0
}

/**
 * The bounds every statement request is held to, before a product module's provider is called.
 *
 * Stated once here rather than in each product module, because a bound each implementation applies
 * for itself is a bound one of them will eventually forget. `INV-15` is not a style rule for a
 * statement: a member's account of ten years' standing holds tens of thousands of movements, and an
 * unbounded request for them is the request that takes the database down.
 */
object StatementWindowPolicy {
    /**
     * The widest window a statement may cover, in days.
     *
     * A year and a day, which is what a full financial year and a comparative annual statement
     * need, and the point past which a request stops being a statement and becomes an export —
     * which is background work with its own budget, not an interactive read.
     */
    const val MAXIMUM_WINDOW_DAYS = 366

    /** A window that ends before it starts, or covers more than [MAXIMUM_WINDOW_DAYS]. */
    const val WINDOW_INVALID = "accounting.statement_window_invalid"

    /** A page size outside `1..finaxis.pagination.max-page-size`. */
    const val PAGE_SIZE_INVALID = "accounting.statement_page_size_invalid"

    /** A page token this module did not seal for this walk, or one that has expired. */
    const val CURSOR_INVALID = "accounting.statement_cursor_invalid"

    /** The ledger recorded a movement behind a statement's cursor mid-walk. */
    const val CURSOR_STALE = "accounting.statement_cursor_stale"

    /**
     * Refuses a query a provider should never be asked to answer.
     *
     * Called by [SubledgerStatementAssembler.statementOf], the one path every statement goes
     * through, before any provider read, so an implementation genuinely never has to defend itself
     * against an unbounded page — a claim worth making only because something enforces it.
     */
    fun require(
        request: SubledgerStatementRequest,
        maxPageSize: Int,
    ) {
        requireWindow(request.fromDate, request.toDate)
        requirePageSize(request.pageSize, maxPageSize)
    }

    private fun requireWindow(
        fromDate: LocalDate,
        toDate: LocalDate,
    ) {
        val detail =
            when {
                toDate.isBefore(fromDate) -> {
                    "A statement window must end on or after it starts."
                }

                // Inclusive of both ends, so the widest legal window is
                // `from + (MAXIMUM_WINDOW_DAYS - 1)`. Comparing against
                // `from + MAXIMUM_WINDOW_DAYS` admitted one day more than the constant and the
                // message both promise.
                fromDate.plusDays(MAXIMUM_WINDOW_DAYS.toLong() - 1).isBefore(toDate) -> {
                    "A statement window covers at most $MAXIMUM_WINDOW_DAYS days."
                }

                else -> {
                    return
                }
            }
        throw InvalidOperationException(code = WINDOW_INVALID, safeDetail = detail)
    }

    private fun requirePageSize(
        pageSize: Int?,
        maxPageSize: Int,
    ) {
        if (pageSize != null && pageSize !in 1..maxPageSize) {
            throw InvalidOperationException(
                code = PAGE_SIZE_INVALID,
                safeDetail = "The page size must be between 1 and $maxPageSize.",
            )
        }
    }
}

/**
 * Turns a provider's reads into a statement, computing the running balance in **one pass over the
 * page**.
 *
 * This exists so that no product module writes the loop itself. The rule it enforces — *"the
 * running balance is opening plus the movements so far, never a query per row"* — is the one a
 * statement implementation gets wrong under deadline, and the failure is invisible in a small test:
 * a per-row balance query returns the same numbers and costs one round trip per line, so it is
 * correct on ten movements and unusable on ten thousand.
 *
 * It touches no database itself, which is what lets a product module test its provider against
 * [SubledgerStatementContract] without a Spring context; [SubledgerStatementCursors] is plain code.
 */
object SubledgerStatementAssembler {
    /**
     * Reads one statement page from [provider], **validating the request before any read runs**.
     *
     * On a page after the first, [request]'s token is opened by [cursors] (refused
     * [StatementWindowPolicy.CURSOR_INVALID] unless this module sealed it for this position,
     * branch and window and it has not expired), and
     * [SubledgerStatementProvider.recordedBehindConsumedRange] is asked whether the ledger recorded
     * a movement behind the cursor since **the previous page** read; if so the page is refused
     * [StatementWindowPolicy.CURSOR_STALE] rather than served short by that movement. The opening
     * of such a page is the balance sealed in the token, never one the caller supplied.
     *
     * Every page then mints its own watermark with [SubledgerStatementProvider.currentWatermark]
     * before it reads its movements, and seals it into its [SubledgerStatement.nextPageToken] with
     * the cursor and the closing balance (#396): the same per-page snapshot the general ledger's
     * walk uses (#384), so a movement recorded mid-walk ahead of the cursor, which a later page
     * serves, is never then refused as stale.
     *
     * A caller must run this whole call inside one transaction at `REPEATABLE_READ` isolation or
     * stronger, so the provider's calls read one consistent snapshot rather than independent
     * `READ COMMITTED` ones with a commit window open between them; see
     * [SubledgerStatementProvider.recordedBehindConsumedRange].
     */
    fun statementOf(
        provider: SubledgerStatementProvider,
        cursors: SubledgerStatementCursors,
        request: SubledgerStatementRequest,
        maxPageSize: Int,
    ): SubledgerStatement {
        StatementWindowPolicy.require(request, maxPageSize)
        val scope =
            SubledgerStatementScope(
                request.actorId,
                request.position,
                request.branchId,
                request.fromDate,
                request.toDate,
            )
        val resume = request.pageToken?.let { cursors.open(it, scope) }
        resume?.let { requireNothingRecordedBehind(provider, request, it) }
        val watermark = provider.currentWatermark()
        val opening =
            resume?.runningBalance
                ?: provider.openingBalanceAt(
                    request.position,
                    request.branchId,
                    request.fromDate.minusDays(1),
                )
        val page =
            provider.movements(
                SubledgerStatementQuery(
                    position = request.position,
                    fromDate = request.fromDate,
                    toDate = request.toDate,
                    branchId = request.branchId,
                    cursor = resume?.after,
                    pageSize = request.pageSize,
                ),
            )
        var running = opening
        val movements =
            page.movements.map { movement ->
                running = running.add(movement.signedAmount)
                movement.copy(runningBalanceSigned = running)
            }
        return SubledgerStatement(
            position = request.position,
            branchId = request.branchId,
            fromDate = request.fromDate,
            toDate = request.toDate,
            openingSigned = opening,
            movements = movements,
            closingSigned = running,
            nextPageToken =
                page.nextCursor?.let {
                    cursors.seal(
                        scope,
                        SubledgerStatementResume(it.copy(recordedThrough = ""), running, watermark),
                    )
                },
        )
    }

    /** Refuses a page when a movement was recorded behind [resume]'s cursor since it was sealed. */
    private fun requireNothingRecordedBehind(
        provider: SubledgerStatementProvider,
        request: SubledgerStatementRequest,
        resume: SubledgerStatementResume,
    ) {
        val behind =
            provider.recordedBehindConsumedRange(
                request.position,
                request.branchId,
                resume.after.copy(recordedThrough = resume.recordedThrough),
            )
        if (behind) {
            throw InvalidOperationException(
                code = StatementWindowPolicy.CURSOR_STALE,
                safeDetail =
                    "The ledger recorded a movement behind this statement's cursor; restart the " +
                        "walk.",
            )
        }
    }
}
