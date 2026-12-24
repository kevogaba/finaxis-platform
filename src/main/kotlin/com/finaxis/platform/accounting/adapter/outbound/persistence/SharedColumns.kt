package com.finaxis.platform.accounting.adapter.outbound.persistence

import org.jooq.Field
import org.jooq.Table

/**
 * The column [name] of a table chosen at run time. Every accounting record and transition log
 * spells its shared columns alike (`id`, `organisation_id`, `created_by`, ...), so one read can
 * serve several of them; a table without the column is a programming error.
 */
internal fun <T : Any> Table<*>.column(
    name: String,
    type: Class<T>,
): Field<T> = requireNotNull(field(name, type)) { "$this has no column $name" }
