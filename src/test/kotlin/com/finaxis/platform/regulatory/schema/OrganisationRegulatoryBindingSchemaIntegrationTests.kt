package com.finaxis.platform.regulatory.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The table `V65` creates (#512, ADR 0060 W2, D4; ERD "Column definitions for the #512 table"):
 * its CHECKs, its unique index and its exclusion constraint, the foreign keys, and the shape of a
 * binding's window.
 *
 * The rows are written as the owner, so the privilege checks are not what is under test here
 * (`ApplicationRolePrivilegesTests` covers those). Every case runs in a transaction that is rolled
 * back, and each refusal is the last statement of its transaction: PostgreSQL aborts a transaction
 * on its first error. A binding is written for the `PLATFORM` organisation, which exists in every
 * database and whose own rule (V20) is not in play here, and for a pack of a market that no
 * deployment uses (`XO`, regulator `R512S`, years 2053 and later), so nothing committed is seen.
 *
 * Each refusal asserts the constraint it names and the SQLSTATE, both exactly, and each shape is
 * built from a valid row with one column changed, so exactly one constraint can fire.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OrganisationRegulatoryBindingSchemaIntegrationTests(
    database: IsolatedPostgresDatabase,
) {
    private val owner: JdbcTemplate = database.ownerJdbcTemplate
    private val transactions = TransactionTemplate(database.ownerTransactionManager)

    @Test
    fun `one binding is in force per date, and the window's ends are inclusive`() {
        rolledBack {
            val pack = insertPack()
            insertBinding(pack, "effective_from" to d(2053, 1, 1))
            refusal("ex_organisation_regulatory_binding_in_force", EXCLUSION_VIOLATION) {
                insertBinding(pack, "effective_from" to d(2053, 6, 1))
            }
        }
        rolledBack {
            val pack = insertPack()
            insertBinding(
                pack,
                "status" to "ENDED",
                "effective_from" to d(2053, 1, 1),
                "effective_to" to d(2053, 6, 30),
            )
            insertBinding(pack, "effective_from" to d(2053, 7, 1))
        }
        rolledBack {
            val pack = insertPack()
            insertBinding(
                pack,
                "status" to "ENDED",
                "effective_from" to d(2053, 1, 1),
                "effective_to" to d(2053, 6, 30),
            )
            refusal("ex_organisation_regulatory_binding_in_force", EXCLUSION_VIOLATION) {
                insertBinding(pack, "effective_from" to d(2053, 6, 30))
            }
        }
    }

    @Test
    fun `one pending request per organisation, and a withdrawn one beside it is allowed`() {
        rolledBack {
            val pack = insertPack()
            insertBinding(pack, *PENDING)
            refusal("uq_organisation_regulatory_binding_pending", UNIQUE_VIOLATION) {
                insertBinding(pack, *PENDING)
            }
        }
        rolledBack {
            val pack = insertPack()
            insertBinding(pack, *WITHDRAWN)
            insertBinding(pack, *PENDING)
        }
    }

    @Test
    fun `a pending request is outside the window, so it may sit beside an active binding`() {
        rolledBack {
            val pack = insertPack()
            insertBinding(pack)
            insertBinding(pack, *PENDING, "effective_from" to d(2053, 7, 1))
        }
    }

    @Test
    fun `a rejected binding dated inside an active one is not in force, so it is allowed`() {
        rolledBack {
            val pack = insertPack()
            insertBinding(pack)
            insertBinding(pack, *REJECTED, "effective_from" to d(2053, 3, 1))
        }
    }

    @Test
    fun `the status is one of the five the table names`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_status", CHECK_VIOLATION) {
                insertBinding(
                    pack,
                    *WITHDRAWN,
                    "status" to "SUSPENDED",
                    "effective_from" to d(2053, 1, 1),
                )
            }
        }
    }

    @Test
    fun `the binding's organisation is a row of organisation`() {
        rolledBack {
            val pack = insertPack()
            refusal("fk_organisation_regulatory_binding_organisation", FOREIGN_KEY_VIOLATION) {
                insertBinding(pack, "organisation_id" to uuidV7())
            }
        }
    }

    @Test
    fun `the row version is never negative`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_version", CHECK_VIOLATION) {
                insertBinding(pack, "row_version" to -1L)
            }
        }
    }

    @Test
    fun `a decision reason of 500 characters is accepted`() {
        rolledBack {
            val pack = insertPack()
            insertBinding(pack, *REJECTED, "decision_reason" to "x".repeat(500))
        }
    }

    @Test
    fun `a binding in force is dated, and a rejected or withdrawn one need not be`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_dated", CHECK_VIOLATION) {
                insertBinding(pack, "effective_from" to null)
            }
        }
        rolledBack {
            val pack = insertPack()
            insertBinding(pack, *REJECTED, "effective_from" to null)
            insertBinding(pack, *WITHDRAWN)
        }
    }

    @Test
    fun `the checker is never the requester`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_second_actor", CHECK_VIOLATION) {
                insertBinding(pack, "approved_by" to REQUESTER)
            }
        }
    }

    @Test
    fun `a rejection carries a reason, and only a rejection does`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision_reason", CHECK_VIOLATION) {
                insertBinding(pack, *REJECTED, "decision_reason" to null)
            }
        }
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision_reason", CHECK_VIOLATION) {
                insertBinding(pack, "decision_reason" to "Not cited")
            }
        }
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision_reason", CHECK_VIOLATION) {
                insertBinding(pack, *REJECTED, "decision_reason" to "   ")
            }
        }
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision_reason", CHECK_VIOLATION) {
                insertBinding(pack, *REJECTED, "decision_reason" to "x".repeat(501))
            }
        }
    }

    @Test
    fun `the decision columns agree with the status`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision", CHECK_VIOLATION) {
                insertBinding(pack, *WITHDRAWN, "approved_by" to CHECKER)
            }
        }
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_decision", CHECK_VIOLATION) {
                insertBinding(pack, *PENDING, "decided_at" to OffsetDateTime.now())
            }
        }
    }

    @Test
    fun `an ended binding has an end`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_ended_closed", CHECK_VIOLATION) {
                insertBinding(pack, "status" to "ENDED", "effective_to" to null)
            }
        }
    }

    @Test
    fun `a window ends no earlier than it starts`() {
        rolledBack {
            val pack = insertPack()
            refusal("chk_organisation_regulatory_binding_window", CHECK_VIOLATION) {
                insertBinding(
                    pack,
                    "status" to "ENDED",
                    "effective_from" to d(2053, 6, 1),
                    "effective_to" to d(2053, 5, 31),
                )
            }
        }
    }

    @Test
    fun `the binding's pack is a row of regulatory_pack`() {
        rolledBack {
            refusal("fk_organisation_regulatory_binding_pack", FOREIGN_KEY_VIOLATION) {
                insertBinding(uuidV7())
            }
        }
    }

    /** Runs [block] in a transaction that is rolled back, whatever it does. */
    private fun rolledBack(block: () -> Unit) {
        transactions.execute { status ->
            try {
                block()
            } finally {
                status.setRollbackOnly()
            }
        }
    }

    /**
     * Asserts that [attempt] is refused by [constraint] with [sqlState], both exactly. It must be
     * the last statement of its transaction: the refusal aborts the transaction.
     */
    private fun refusal(
        constraint: String,
        sqlState: String,
        attempt: () -> Unit,
    ) {
        val failure =
            try {
                attempt()
                fail("expected $constraint to refuse this row, but the statement succeeded")
            } catch (ex: DataAccessException) {
                ex
            }
        val server =
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<PSQLException>()
                .firstOrNull()
                ?.serverErrorMessage
        assertEquals(
            constraint,
            server?.getConstraint(),
            "the violated constraint, but the failure was: ${failure.mostSpecificCause.message}",
        )
        assertEquals(
            sqlState,
            server?.getSQLState(),
            "the SQLSTATE of the refusal by $constraint",
        )
    }

    /** Inserts one market-XO pack (regulator `R512S`) for the caller's transaction. */
    private fun insertPack(): UUID =
        owner.queryForObject(
            """
            INSERT INTO public.regulatory_pack (
                pack_code, market_code, regulator, licence_class, name, status,
                created_at, updated_at
            )
            VALUES ('XO-R512S-LXO', 'XO', 'R512S', 'LXO', 'Schema test pack', 'ACTIVE',
                now(), now())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
        ) ?: error("the pack insert returned no id")

    /**
     * Inserts one binding of the PLATFORM organisation to [pack], as the owner. The default is an
     * `ACTIVE` binding from 2053-01-01, open-ended, decided by [CHECKER] for [REQUESTER]; a case
     * changes the columns it needs, and [overrides] wins over a status preset.
     */
    private fun insertBinding(
        pack: UUID,
        vararg overrides: Pair<String, Any?>,
    ) {
        val row: Map<String, Any?> = BASE_ROW + ("pack_id" to pack) + overrides
        val columns = row.keys.toList()
        owner.update(
            "INSERT INTO public.organisation_regulatory_binding (${columns.joinToString()}) " +
                "VALUES (${columns.joinToString { "?::${CASTS.getValue(it)}" }})",
            *row.values.toTypedArray(),
        )
    }

    private fun d(
        year: Int,
        month: Int,
        day: Int,
    ): LocalDate = LocalDate.of(year, month, day)

    private companion object {
        val PLATFORM: UUID = UUID(0L, 0L)
        val REQUESTER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()

        /** The overrides that make a row a pending request, a withdrawal or a rejection. */
        val PENDING: Array<Pair<String, Any?>> =
            arrayOf(
                "status" to "PENDING_APPROVAL",
                "effective_from" to null,
                "approved_by" to null,
                "decided_at" to null,
            )
        val WITHDRAWN: Array<Pair<String, Any?>> =
            arrayOf(
                "status" to "WITHDRAWN",
                "effective_from" to null,
                "approved_by" to null,
                "decided_at" to OffsetDateTime.now(),
            )
        val REJECTED: Array<Pair<String, Any?>> =
            arrayOf(
                "status" to "REJECTED",
                "effective_from" to null,
                "approved_by" to CHECKER,
                "decided_at" to OffsetDateTime.now(),
                "decision_reason" to "Not cited",
            )

        /** An `ACTIVE` binding from 2053-01-01, open-ended, for the default pack. */
        val BASE_ROW: Map<String, Any?> =
            mapOf(
                "organisation_id" to PLATFORM,
                "status" to "ACTIVE",
                "effective_from" to LocalDate.of(2053, 1, 1),
                "effective_to" to null,
                "requested_by" to REQUESTER,
                "requested_at" to OffsetDateTime.now(),
                "approved_by" to CHECKER,
                "decided_at" to OffsetDateTime.now(),
                "decision_reason" to null,
                "created_at" to OffsetDateTime.now(),
                "updated_at" to OffsetDateTime.now(),
            )

        /** The SQL type each column is cast to, so a `null` binds with its column's type. */
        val CASTS: Map<String, String> =
            mapOf(
                "organisation_id" to "uuid",
                "pack_id" to "uuid",
                "status" to "text",
                "effective_from" to "date",
                "effective_to" to "date",
                "requested_by" to "uuid",
                "requested_at" to "timestamptz",
                "approved_by" to "uuid",
                "row_version" to "bigint",
                "decided_at" to "timestamptz",
                "decision_reason" to "text",
                "created_at" to "timestamptz",
                "updated_at" to "timestamptz",
            )

        /** SQLSTATE `23514`, `check_violation`. */
        const val CHECK_VIOLATION = "23514"

        /** SQLSTATE `23505`, `unique_violation`. */
        const val UNIQUE_VIOLATION = "23505"

        /** SQLSTATE `23503`, `foreign_key_violation`. */
        const val FOREIGN_KEY_VIOLATION = "23503"

        /** SQLSTATE `23P01`, `exclusion_violation`. */
        const val EXCLUSION_VIOLATION = "23P01"
    }
}
