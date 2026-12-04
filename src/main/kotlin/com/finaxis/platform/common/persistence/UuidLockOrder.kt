package com.finaxis.platform.common.persistence

import java.util.UUID

/**
 * The one order in which a transaction takes several row locks named by UUID (PST-19, #398).
 *
 * Two transactions that lock an overlapping set of rows cannot deadlock each other on those rows if
 * both take them in one total order. Some lockers order in SQL (`ORDER BY id ... FOR UPDATE`), and
 * PostgreSQL orders `uuid` **unsigned and bytewise** (`uuid_cmp` is a `memcmp` of the 16 bytes);
 * others sort in the application before locking one row at a time, and `java.util.UUID.compareTo`
 * compares the two 64-bit halves as **signed** numbers. The two orders disagree whenever an id has
 * the top bit of either half set: `80000000-…` sorts after `7fffffff-…` in PostgreSQL and before it
 * in Java. They coincide for the UUIDv7 ids this platform generates until about the year 6429,
 * which is why the mismatch had never bitten, but an id from anywhere else (an import, a fixture, a
 * legacy key) would invert the order between a SQL-ordered and an application-ordered locker of the
 * same rows.
 *
 * [COMPARATOR] is PostgreSQL's order, so an application-side sort and an `ORDER BY id` agree for
 * every id; `UuidLockOrderIntegrationTests` proves it against the database on ids that expose the
 * difference. Every application-side sort of ids that are about to be locked goes through [sorted].
 */
object UuidLockOrder {
    /** PostgreSQL's `uuid` order: the most significant half unsigned, then the least. */
    val COMPARATOR: Comparator<UUID> =
        compareBy<UUID> { it.mostSignificantBits.toULong() }
            .thenBy { it.leastSignificantBits.toULong() }

    /** [ids] without duplicates, in the order PostgreSQL's `ORDER BY id` would return them. */
    fun sorted(ids: Iterable<UUID>): List<UUID> = ids.distinct().sortedWith(COMPARATOR)
}
