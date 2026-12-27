package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Full-stack proof of `/api/v1/tenant/payment-file-profiles` (#568, ADR 0067 M9). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class FileProfileApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = PaymentFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `a CSV layout is stored as stated and read back the same`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val created = create(tenant, "BANK_CSV", layout = CSV).expect(201)
                assertEquals("ACTIVE", created.text("status"))

                val read = get(tenant.caller(), "$PROFILES/${created.id()}").expect(200)
                assertEquals(created, read)
                val layout = read.required("layout")
                assertEquals("SEMICOLON", layout.text("delimiter"))
                assertEquals("UTF_8", layout.text("encoding"))
                assertEquals("CODE", layout.text("direction"))
                assertEquals("CR", layout.required("in_codes").get(0).asString())
                assertEquals(
                    listOf("Date", "Ref", "Amount", "Type"),
                    layout.required("columns").values().map { it.text("header") },
                )
            }

        @Test
        fun `the longest layout the rules accept fits, and a longer one is refused`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                create(tenant, "LONG", "PAYOUT_BATCH", layout = filled(42)).expect(201)
                create(tenant, "LONGER", "PAYOUT_BATCH", layout = filled(98)).refused(422, INVALID)
            }

        @Test
        fun `a published format has no layout and a CSV one needs it`() =
            with(requests) {
                val tenant = fixture.tenant()
                val swift = create(tenant, "SWIFT", format = "MT940").expect(201)
                assertTrue(swift.required("layout").isNull)

                create(tenant, "NO_LAYOUT").refused(422, INVALID)
                create(tenant, "BOTH", format = "MT940", layout = CSV).refused(422, INVALID)
                create(tenant, "PAY", kind = "PAYOUT_BATCH", format = "CAMT_053")
                    .refused(422, INVALID)
                create(tenant, "lower", format = "MT940").refused(422, "payments.code_invalid")
                create(tenant, "SWIFT", format = "MT940")
                    .refused(409, "payments.file_profile_code_taken")
            }

        @Test
        fun `a list is one tenant's, of the kind and status asked for`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val old = create(tenant, "OLD", format = "MT940").expect(201).id()
                create(tenant, "NEW", format = "CAMT_053").expect(201)
                send(tenant.caller(), "$PROFILES/$old/retire").expect(200)
                create(fixture.tenant(), "OTHER", format = "MT940").expect(201)

                fun codes(query: String) =
                    get(tenant.caller(), "$PROFILES$query")
                        .expect(200)
                        .required("items")
                        .values()
                        .map { it.text("code") }
                assertEquals(listOf("NEW", "OLD"), codes(""))
                assertEquals(listOf("OLD"), codes("?kind=STATEMENT&status=RETIRED"))
                assertEquals(emptyList(), codes("?kind=PAYOUT_BATCH"))
                get(tenant.caller(), "$PROFILES?size=101").expect(400)
            }

        @Test
        fun `a profile is retired once, with one audit row for each act`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val id = create(tenant, "ONCE", format = "MT940").expect(201).id()
                val retired = send(tenant.caller(), "$PROFILES/$id/retire").expect(200)
                assertEquals("RETIRED", retired.text("status"))
                send(tenant.caller(), "$PROFILES/$id/retire")
                    .refused(409, "payments.file_profile_retired")

                assertEquals(
                    listOf("file_profile.create", "file_profile.retire"),
                    dsl
                        .select(AUDIT_EVENT.ACTION)
                        .from(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .and(AUDIT_EVENT.ACTION.like("file_profile.%"))
                        .orderBy(AUDIT_EVENT.ACTION)
                        .fetch(AUDIT_EVENT.ACTION),
                )
            }

        @Test
        fun `a repeat replays, and the permissions and the tenant are checked`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val key = uuidV7()
                val id = create(tenant, "KEYED", format = "MT940", key = key).expect(201).id()
                assertEquals(
                    id,
                    create(tenant, "KEYED", format = "MT940", key = key).expect(201).id(),
                )

                val outsider = Caller(tenant.id, fixture.outsider())
                get(outsider, PROFILES).expect(403)
                get(outsider, "$PROFILES/$id").expect(403)
                send(outsider, "$PROFILES/$id/retire").expect(403)
                val other = fixture.tenant().caller()
                get(other, "$PROFILES/$id").expect(404)
                send(other, "$PROFILES/$id/retire").expect(404)
            }

        @Suppress("LongParameterList") // A test request, one field each.
        private fun create(
            tenant: Tenant,
            code: String,
            kind: String = "STATEMENT",
            format: String = "CSV",
            layout: Map<String, Any?>? = null,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            requests.send(
                tenant.caller(),
                PROFILES,
                mapOf(
                    "code" to code,
                    "name" to "Statement",
                    "kind" to kind,
                    "format" to format,
                    "layout" to layout,
                ),
                key = key,
            )

        /** 60 columns with texts of [length] quotes; JSON stores a quote as two bytes. */
        private fun filled(length: Int): Map<String, Any?> {
            val needed =
                listOf("ACCOUNT", "AMOUNT", "REFERENCE").map {
                    mapOf("meaning" to it, "header" to it)
                }
            val quotes = "\"".repeat(length)
            val fixed =
                List(60 - needed.size) {
                    mapOf("meaning" to "FIXED_TEXT", "header" to "$it$quotes", "text" to quotes)
                }
            return mapOf("columns" to needed + fixed)
        }

        private fun Tenant.caller() = Caller(id, maker)

        private companion object {
            const val PROFILES = ApiPaths.PAYMENT_FILE_PROFILES
            const val INVALID = "payments.file_profile_layout_invalid"
            val CSV: Map<String, Any?> =
                mapOf(
                    "columns" to
                        listOf(
                            mapOf("meaning" to "BOOKED_DATE", "header" to "Date"),
                            mapOf("meaning" to "REFERENCE", "header" to "Ref"),
                            mapOf("meaning" to "AMOUNT", "header" to "Amount"),
                            mapOf("meaning" to "DIRECTION", "header" to "Type"),
                        ),
                    "delimiter" to "SEMICOLON",
                    "date_format" to "dd/MM/yyyy",
                    "direction" to "CODE",
                    "in_codes" to listOf("CR"),
                    "out_codes" to listOf("DR"),
                )
        }
    }
