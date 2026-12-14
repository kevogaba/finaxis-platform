package com.finaxis.platform.accounting.adapter.outbound.persistence

/**
 * Unwraps a jOOQ column read that the schema declares `NOT NULL`.
 *
 * jOOQ types every column read as nullable, whatever its constraint, so a store that reads a
 * `NOT NULL` column has to say once that it is not null. This is that statement: it fails with a
 * message that names no value, so a broken schema assumption surfaces as one clear error and no
 * amount, account or identifier reaches a log. Use it instead of `!!`, which detekt's
 * `UnsafeCallOnNullableType` refuses.
 */
internal inline fun <T : Any> T?.requireValue(): T =
    checkNotNull(this) { "A column the schema declares NOT NULL was read as null." }
