package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadStatementJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadStatementJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.StatementLineCiphertextSource
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the statement routes (#571, ADR 0067 M9): a file is stored, read once by its
 * job and kept whole or refused, and a transaction two files repeat is kept once.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class StatementImportApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val reading: ReadStatementJobRequestHandler,
        context: ApplicationContext,
    ) {
        private val envelopes = context.getBean(StatementLineCiphertextSource::class.java)
        private val keys = context.getBean(TenantDataKeyService::class.java)
        private val transactions = context.getBean(TransactionTemplate::class.java)
        private val fixture = PaymentFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        /** A society with one approved settlement account that has a statement profile. */
        private data class Bank(
            val tenant: Tenant,
            val account: UUID,
        ) {
            val caller get() = Caller(tenant.id, tenant.maker)
            val uploads get() = "${ApiPaths.SETTLEMENT_ACCOUNTS}/$account/statement-imports"
        }

        @Test
        fun `a file is read once after its upload, and its lines are listed in its order`() =
            with(requests) {
                val bank = bank()
                val uploaded = send(bank, FIRST).expect(201)
                assertEquals("UPLOADED", uploaded.text("status"))
                assertTrue(uploaded.required("line_count").isNull)

                read(bank, uploaded.id())
                val parsed = get(bank.caller, "$IMPORTS/${uploaded.id()}").expect(200)
                assertEquals("PARSED", parsed.text("status"))
                assertEquals("3", parsed.text("line_count"))
                assertEquals("3", parsed.text("new_line_count"))
                read(bank, uploaded.id())
                assertEquals(parsed, get(bank.caller, "$IMPORTS/${uploaded.id()}").expect(200))

                val lines = lines(bank, uploaded.id())
                assertEquals(listOf("R1", "R1", "R2"), lines.map { it.text("reference") })
                assertEquals(listOf("IN", "OUT", "IN"), lines.map { it.text("direction") })
                assertEquals("1500.00", lines.first().text("amount"))
                assertEquals("01-12-2026", lines.first().text("booked_on"))
                assertEquals(PAYER, lines.first().text("details"))
                assertEquals("SAC0001", lines.first().text("member_number"))
                assertEquals(3, lines(bank, uploaded.id(), "?match_status=UNMATCHED").size)
                assertEquals(0, lines(bank, uploaded.id(), "?match_status=IGNORED").size)
            }

        @Test
        fun `what two files repeat is kept once, two equal payments of one file both`() =
            with(requests) {
                val bank = bank()
                read(bank, send(bank, FIRST).expect(201).id())
                val twice = "02/12/2026;R3;50.00;CR;Again;\n"
                val second = send(bank, FIRST + twice + twice).expect(201).id()
                read(bank, second)

                val parsed = get(bank.caller, "$IMPORTS/$second").expect(200)
                assertEquals("5", parsed.text("line_count"))
                assertEquals("2", parsed.text("new_line_count"))
                assertEquals(listOf("R3", "R3"), lines(bank, second).map { it.text("reference") })
            }

        @Test
        fun `the same file is taken once, but the same request is answered again`() =
            with(requests) {
                val bank = bank()
                val key = uuidV7()
                val id = send(bank, FIRST, key).expect(201).id()
                assertEquals(id, send(bank, FIRST, key).expect(201).id())
                send(bank, FIRST).refused(409, "payments.statement_duplicate")
                assertEquals(1, imports(bank))
            }

        @Test
        fun `a file with one bad line is refused whole, destroyed, and may be sent again`(): Unit =
            with(requests) {
                val bank = bank()
                val bad = FIRST + "31/02/2026;R9;1.00;CR;Bad date;\n"
                val id = send(bank, bad).expect(201).id()
                read(bank, id)

                val refused = get(bank.caller, "$IMPORTS/$id").expect(200)
                assertEquals("REFUSED", refused.text("status"))
                val finding = refused.required("findings").single()
                assertEquals("DATE_INVALID", finding.text("code"))
                assertEquals("5", finding.text("line"))
                assertEquals(0, lines(bank, id).size)
                assertTrue(objectStatus(id) in setOf("PURGING", "PURGED"))
                send(bank, bad).expect(201)
            }

        @Test
        fun `an upload needs a period, an approved account and its statement profile`() =
            with(requests) {
                val bank = bank()
                listOf("from=02-12-2026&to=01-12-2026", "from=01-12-2025&to=02-12-2026")
                    .map { it.replace("from", "period_from").replace("to=", "period_to=") }
                    .forEach { period ->
                        upload(bank.caller, "${bank.uploads}?$period", FIRST.toByteArray())
                            .refused(422, "payments.statement_period_invalid")
                    }
                upload(bank.caller, bank.uploads, FIRST.toByteArray()).expect(400)

                val bare = account(fixture.tenant(), profile = null)
                send(bare, FIRST).refused(409, "payments.statement_profile_missing")
                send(account(fixture.tenant(), profile = null, approve = false), FIRST)
                    .refused(409, "payments.settlement_account_not_approved")
            }

        @Test
        fun `only a holder of the codes uploads and reads, and another tenant finds nothing`() =
            with(requests) {
                val bank = bank()
                val id = send(bank, FIRST).expect(201).id()
                val outsider = Caller(bank.tenant.id, fixture.outsider())
                upload(outsider, bank.uploads + PERIOD, FIRST.toByteArray()).expect(403)
                val reads = listOf(IMPORTS, "$IMPORTS/$id", "$IMPORTS/$id/lines")
                reads.forEach { get(outsider, it).expect(403) }

                val other = bank().caller
                upload(other, bank.uploads + PERIOD, FIRST.toByteArray()).expect(404)
                get(other, "$IMPORTS/$id").expect(404)
                get(other, "$IMPORTS/$id/lines").expect(404)
                assertEquals(0, get(other, IMPORTS).expect(200).required("items").size())
                val filters =
                    listOf("settlement_account_id=${bank.account}", "status=UPLOADED")
                filters.forEach {
                    val listed = get(bank.caller, "$IMPORTS?$it").expect(200)
                    assertEquals(id, listed.required("items").single().id())
                }
                val none = get(bank.caller, "$IMPORTS?status=REFUSED").expect(200)
                assertEquals(0, none.required("items").size())
            }

        @Test
        fun `who paid is sealed, sealed again on a rotation, and in no audit row`() =
            with(requests) {
                val bank = bank()
                val id = send(bank, FIRST).expect(201).id()
                read(bank, id)
                val sealed = sealed(id)
                assertEquals(2, sealed.size)
                assertTrue(sealed.none { "DOE" in it || "SAC0001" in it })
                val audit =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(bank.tenant.id))
                        .and(AUDIT_EVENT.ACTION.eq("statement.import"))
                        .fetch()
                assertEquals(1, audit.size)
                val stored = checkNotNull(audit.single().metadataJsonb)
                val facts = stored.data().withoutIdsAndTimes()
                listOf("DOE", "SAC0001", "1500", "R1").forEach { assertTrue(it !in facts, it) }

                val before = lines(bank, id)
                keys.rotate(bank.tenant.id, bank.tenant.maker, "rotate")
                val moved =
                    transactions.execute {
                        TenantDataScope.within(bank.tenant.id) {
                            envelopes.reencryptBatch(bank.tenant.id, 2, BATCH)
                        }
                    }
                assertEquals(2, moved)
                assertEquals(setOf(2), sealed(id).map(TenantCiphertext::keyVersionOf).toSet())
                assertEquals(before, lines(bank, id))
            }

        private fun bank(): Bank {
            val tenant = fixture.tenant()
            val profile =
                with(requests) {
                    send(Caller(tenant.id, tenant.maker), ApiPaths.PAYMENT_FILE_PROFILES, PROFILE)
                        .expect(201)
                        .id()
                }
            return account(tenant, profile)
        }

        private fun account(
            tenant: Tenant,
            profile: UUID?,
            approve: Boolean = true,
        ): Bank =
            with(requests) {
                val id =
                    send(
                        Caller(tenant.id, tenant.maker),
                        ApiPaths.SETTLEMENT_ACCOUNTS,
                        mapOf(
                            "code" to "MAIN",
                            "name" to "Main account",
                            "kind" to "BANK",
                            "branch_id" to tenant.branch,
                            "mapping_set_id" to tenant.mappingSet,
                            "statement_profile_id" to profile,
                        ),
                    ).expect(201).id()
                if (approve) {
                    val path = "${ApiPaths.SETTLEMENT_ACCOUNTS}/$id/approve"
                    send(Caller(tenant.id, tenant.checker), path).expect(200)
                }
                Bank(tenant, id)
            }

        private fun send(
            bank: Bank,
            file: String,
            key: UUID = uuidV7(),
        ) = requests.upload(bank.caller, bank.uploads + PERIOD, file.toByteArray(), key)

        /** Runs the job the upload asked for. */
        private fun read(
            bank: Bank,
            id: UUID,
        ) = reading.run(ReadStatementJobRequest(bank.tenant.id, id))

        private fun lines(
            bank: Bank,
            id: UUID,
            query: String = "",
        ): List<JsonNode> =
            with(requests) {
                val page = get(bank.caller, "$IMPORTS/$id/lines$query").expect(200)
                page.required("items").toList()
            }

        private fun imports(bank: Bank): Int =
            dsl.fetchCount(STATEMENT_IMPORT, STATEMENT_IMPORT.ORGANISATION_ID.eq(bank.tenant.id))

        private fun objectStatus(id: UUID): String? =
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(STORED_OBJECT)
                .join(STATEMENT_IMPORT)
                .on(STATEMENT_IMPORT.STORED_OBJECT_ID.eq(STORED_OBJECT.ID))
                .where(STATEMENT_IMPORT.ID.eq(id))
                .fetchOne(STORED_OBJECT.STATUS)

        /** The envelopes of an import; a line that says nothing of the payer has none. */
        private fun sealed(id: UUID): List<String> =
            dsl
                .select(STATEMENT_LINE.DETAILS_ENC)
                .from(STATEMENT_LINE)
                .where(STATEMENT_LINE.STATEMENT_IMPORT_ID.eq(id))
                .fetch(STATEMENT_LINE.DETAILS_ENC)
                .filterNotNull()

        private companion object {
            const val IMPORTS = ApiPaths.STATEMENT_IMPORTS
            const val PERIOD = "?period_from=01-12-2026&period_to=31-12-2026"
            const val PAYER = "Paid by JANE DOE"
            const val BATCH = 50
            const val FIRST =
                "Date;Ref;Amount;Type;Details;Account\n" +
                    "01/12/2026;R1;1500.00;CR;$PAYER;sac 0001\n" +
                    "01/12/2026;R1;15.00;DR;Charge;\n" +
                    "02/12/2026;R2;200.00;CR;;\n"
            val PROFILE: Map<String, Any?> =
                mapOf(
                    "code" to "BANK_CSV",
                    "name" to "Bank statement",
                    "kind" to "STATEMENT",
                    "format" to "CSV",
                    "layout" to
                        mapOf(
                            "columns" to
                                listOf(
                                    "BOOKED_DATE" to "Date",
                                    "REFERENCE" to "Ref",
                                    "AMOUNT" to "Amount",
                                    "DIRECTION" to "Type",
                                    "DETAILS" to "Details",
                                    "MEMBER_NUMBER" to "Account",
                                ).map { mapOf("meaning" to it.first, "header" to it.second) },
                            "delimiter" to "SEMICOLON",
                            "date_format" to "dd/MM/uuuu",
                            "direction" to "CODE",
                            "in_codes" to listOf("CR"),
                            "out_codes" to listOf("DR"),
                        ),
                )
        }
    }
