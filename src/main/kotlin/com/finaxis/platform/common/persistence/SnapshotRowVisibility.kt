package com.finaxis.platform.common.persistence

import org.jooq.Condition
import org.jooq.Field
import org.jooq.impl.DSL
import java.math.BigDecimal

/**
 * Whether a row's inserting transaction was visible in a stored `pg_snapshot` token, **correct at
 * every transaction-id epoch** (BAL-05, RUL-15).
 *
 * ## The defect this replaces
 *
 * Both stale-cursor checks compared a row's `xmin` against a snapshot minted earlier in the walk,
 * by turning the `xmin` into text and the text into an `xid8`. That cast is wrong in a way that
 * cannot be seen on a young cluster. `xmin` is a **32-bit** `xid`; a snapshot holds **64-bit**
 * `xid8` values, whose upper half is the epoch the cluster has wrapped through. A text round trip
 * turns the 32-bit value into an `xid8` of **epoch 0**, so once the cluster has consumed 2^32
 * transaction ids every row reads as older than the snapshot's own `xmin`, which `pg_visible_in_
 * snapshot` answers with *visible*. A line recorded behind the cursor after the snapshot was
 * minted is then never flagged, and the page is silently short: the one failure the check exists
 * to catch, failing open, and only after years of operation on a busy ledger, so no test on a
 * fresh database sees it.
 *
 * It was reproduced on PostgreSQL 18.4 by forcing the epoch of a scratch cluster with `pg_resetwal
 * -e 1` (and across the wrap from epoch 1 to 2): the old expression flagged none of the rows the
 * snapshot had not seen, this one flags all of them, at epoch 0, 1 and across the wrap.
 *
 * ## What it does instead
 *
 * The 32-bit value is widened to the 64-bit id it must have had, relative to the **next
 * transaction id the live snapshot knows** (`pg_snapshot_xmax(pg_current_snapshot())`, which takes
 * no transaction id of its own, unlike `pg_current_xact_id()`): the largest id below it that is
 * congruent to the row's `xmin` modulo 2^32. That is exact for any row whose `xmin` was assigned
 * within the last 2^32 transactions, and in particular for every row not yet frozen, since
 * PostgreSQL forces a freeze long before 2^31.
 *
 * Two residual cases are named rather than hidden. A **frozen** row keeps its original `xmin` in
 * the system column (since 9.4 freezing sets an infomask bit and does not overwrite it), so one
 * frozen more than 2^32 transactions ago widens to an id in the wrong epoch; it can then read as
 * *not visible* in a recent snapshot and make a cursor refuse spuriously, which fails closed (the
 * walk restarts) and is possible only for a cursor minted a whole epoch of transactions after the
 * row froze. And a row written by the **checking transaction itself** after its snapshot would
 * widen one epoch low; these checks are read-only, so there is none.
 *
 * Both reads must run in the same `REPEATABLE_READ` transaction as the page they guard, which
 * accounting's `SnapshotIsolationGuard` already requires of every
 * caller, so the "next transaction id" used here is the snapshot the page itself reads.
 */
object SnapshotRowVisibility {
    /** 2^32: the span of a 32-bit transaction id, and so of one epoch. */
    private const val EPOCH_SPAN = "4294967296"

    /**
     * The next transaction id of the **live** snapshot, 64-bit, as a number.
     *
     * `pg_snapshot_xmax` is the first id not yet completed when the snapshot was taken, so no row
     * the snapshot can see has an id at or above it.
     */
    val LIVE_NEXT_XID: Field<BigDecimal> =
        DSL.field(
            "pg_catalog.pg_snapshot_xmax(pg_catalog.pg_current_snapshot())::text::numeric",
            BigDecimal::class.java,
        )

    /**
     * The snapshot this transaction reads in, as the text token a page seals and [notVisibleIn]
     * later takes. It means something only at `REPEATABLE_READ` or stronger.
     */
    val LIVE_SNAPSHOT: Field<String> =
        DSL.field("pg_catalog.pg_current_snapshot()::text", String::class.java)

    /** The row's own `xmin` system column, unqualified: the one table of a plain `FROM`. */
    val ROW_XMIN: Field<*> = DSL.field("xmin")

    /**
     * [xmin] widened to the 64-bit transaction id it had, given [nextXid] as the cluster's next id.
     *
     * With `n = nextXid` and `x = xmin`, the largest `X < n` with `X = x (mod 2^32)`, which is
     * `n - 1 - ((n - 1 - x) mod 2^32)`. When `x >= n` the cluster is still in epoch 0 and `x` is
     * the id itself, so it is returned as it is rather than driven negative.
     *
     * [nextXid] is a parameter so a test can place the same rows in any epoch (a cluster at epoch
     * `k` is a cluster at epoch 0 with every id shifted by `k * 2^32`); production passes
     * [LIVE_NEXT_XID], the default.
     */
    fun widened(
        xmin: Field<*> = ROW_XMIN,
        nextXid: Field<BigDecimal> = LIVE_NEXT_XID,
    ): Field<BigDecimal> =
        DSL.field(
            "(CASE WHEN ({1})::text::numeric >= ({0}) THEN ({1})::text::numeric " +
                "ELSE ({0}) - 1 - ((({0}) - 1 - ({1})::text::numeric) % $EPOCH_SPAN) END)",
            BigDecimal::class.java,
            nextXid,
            xmin,
        )

    /**
     * True for a row whose inserting transaction was **not** visible in [recordedThrough]: a row
     * committed after the snapshot was taken, or in flight when it was.
     *
     * [recordedThrough] is a `pg_current_snapshot()::text` token, bound as a parameter and never
     * interpolated, because a public API accepting a cursor would hand this value to PostgreSQL on
     * a client's word.
     */
    fun notVisibleIn(
        recordedThrough: String,
        xmin: Field<*> = ROW_XMIN,
        nextXid: Field<BigDecimal> = LIVE_NEXT_XID,
    ): Condition =
        DSL.condition(
            "NOT pg_catalog.pg_visible_in_snapshot(({0})::text::xid8, ({1})::pg_snapshot)",
            widened(xmin, nextXid),
            DSL.`val`(recordedThrough),
        )
}
