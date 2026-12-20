package com.finaxis.platform.segregation.engine

import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

/**
 * The digest of one tenant's rows, read as the owner (#514, decision L, oracle 4). It catches a
 * cross-tenant write through any route or store, whether or not a response shows it: the same
 * digest before and after a probe proves B's rows did not move.
 *
 * Read-only. The tables are every `public` table with an `organisation_id` column, plus
 * `organisation`, which keys its tenant by `id`, `api_idempotency_record`, which keys it by
 * `scope_organisation_id`, and the two user tables, which hold no
 * `organisation_id` and are reached through the membership of each user (`user_account` by its
 * `id`, `keycloak_identity_link` by its `user_id`). A user in two tenants is in both digests.
 *
 * Known limits: a user who belongs to B and to A is digested for B too, so a change to that user
 * is reported against B; that can only over-report. A table with neither an organisation column
 * nor a membership link is outside the digest, and the foreign-data oracle is the only check there.
 */
class TenantDataDigest(
    private val ownerDsl: DSLContext,
) {
    /** `table -> (count, md5)` of [organisationId]'s rows, except the [exempt] tables. */
    fun take(
        organisationId: UUID,
        exempt: Set<String>,
    ): Map<String, Pair<Long, String>> =
        tenantTables()
            .filter { it.table !in exempt }
            .associate { it.table to digestOf(it, organisationId) }

    /**
     * The lower-cased text of every `id` and `guid` of [organisationId]'s rows in the digested
     * tables. The foreign-data oracle (decision L, oracle 2) names each of them, so a response that
     * carries any row of B's, not only a seeded resource, is caught. A table with neither column
     * contributes nothing.
     */
    fun identifiersOf(organisationId: UUID): Set<String> {
        val columns = identifierColumns()
        return tenantTables()
            .flatMap { table ->
                columns[table.table].orEmpty().flatMap { column ->
                    valuesOf(table, column, organisationId)
                }
            }.map { it.lowercase() }
            .toSet()
    }

    /** The tables to digest and how each one is tied to the tenant. */
    private fun tenantTables(): List<TenantTable> {
        val withColumn =
            ownerDsl
                .select(DSL.field(DSL.name("table_name"), String::class.java))
                .from(DSL.table(DSL.name("information_schema", "columns")))
                .where(DSL.field(DSL.name("table_schema"), String::class.java).eq("public"))
                .and(DSL.field(DSL.name("column_name"), String::class.java).eq(ORGANISATION_COLUMN))
                .fetchInto(String::class.java)
                .map { TenantTable(it, Scope.Column(ORGANISATION_COLUMN)) }
        return withColumn +
            TenantTable(ORGANISATION_TABLE, Scope.Column("id")) +
            TenantTable(IDEMPOTENCY_TABLE, Scope.Column(IDEMPOTENCY_COLUMN)) +
            TenantTable("user_account", Scope.Member("id")) +
            TenantTable("keycloak_identity_link", Scope.Member("user_id"))
    }

    /** The `id` and `guid` columns each public table holds, by table name. */
    private fun identifierColumns(): Map<String, List<String>> =
        ownerDsl
            .select(
                DSL.field(DSL.name("table_name"), String::class.java),
                DSL.field(DSL.name("column_name"), String::class.java),
            ).from(DSL.table(DSL.name("information_schema", "columns")))
            .where(DSL.field(DSL.name("table_schema"), String::class.java).eq("public"))
            .and(DSL.field(DSL.name("column_name"), String::class.java).`in`(ID_COLUMNS))
            .fetch()
            .groupBy({ it.value1() }, { it.value2() })

    private fun valuesOf(
        table: TenantTable,
        column: String,
        organisationId: UUID,
    ): List<String> =
        ownerDsl
            .select(DSL.field(DSL.name("t", column)).cast(String::class.java))
            .from(DSL.table(DSL.name("public", table.table)).`as`(DSL.name("t")))
            .where(conditionOf(table, organisationId))
            .fetchInto(String::class.java)
            .filterNotNull()

    private fun digestOf(
        table: TenantTable,
        organisationId: UUID,
    ): Pair<Long, String> {
        val alias = DSL.name("t")
        val row =
            ownerDsl
                .select(
                    DSL.field("count(*)", Long::class.java),
                    DSL.field(DIGEST_SQL, String::class.java),
                ).from(DSL.table(DSL.name("public", table.table)).`as`(alias))
                .where(conditionOf(table, organisationId))
                .fetchOne()
                ?: error("the digest of ${table.table} returned no row")
        return checkNotNull(row.value1()) to checkNotNull(row.value2())
    }

    /** The rows of [table] that belong to [organisationId], per its [Scope]. */
    private fun conditionOf(
        table: TenantTable,
        organisationId: UUID,
    ): Condition =
        when (val scope = table.scope) {
            is Scope.Column -> {
                DSL.field(DSL.name("t", scope.name), UUID::class.java).eq(organisationId)
            }

            is Scope.Member -> {
                DSL
                    .field(DSL.name("t", scope.column), UUID::class.java)
                    .`in`(
                        DSL
                            .select(DSL.field(DSL.name("user_id"), UUID::class.java))
                            .from(DSL.table(DSL.name("public", MEMBERSHIP_TABLE)))
                            .where(
                                DSL
                                    .field(DSL.name("organisation_id"), UUID::class.java)
                                    .eq(organisationId),
                            ),
                    )
            }
        }

    /** How a digested table is tied to its tenant. */
    private sealed interface Scope {
        /** The tenant is named by [name] in the table's own column. */
        data class Column(
            val name: String,
        ) : Scope

        /** A user's rows: [column] names a user, who must be a member of the tenant. */
        data class Member(
            val column: String,
        ) : Scope
    }

    /** A digested table and how it is tied to the tenant. */
    private data class TenantTable(
        val table: String,
        val scope: Scope,
    )

    private companion object {
        const val ORGANISATION_COLUMN = "organisation_id"
        const val ORGANISATION_TABLE = "organisation"

        /**
         * The idempotency record names its tenant by `scope_organisation_id` (its key is that and
         * the client's key), so it is digested by that column, not left outside the digest.
         */
        const val IDEMPOTENCY_TABLE = "api_idempotency_record"
        const val IDEMPOTENCY_COLUMN = "scope_organisation_id"
        const val MEMBERSHIP_TABLE = "user_organisation_membership"
        val ID_COLUMNS = listOf("id", "guid")

        /** The md5 of the rows in text order, `'|'`-joined (decision L, oracle 4). */
        const val DIGEST_SQL = "md5(coalesce(string_agg(t::text, '|' order by t::text), ''))"
    }
}
