package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests.Month
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.checkoff.CheckoffLineCrediting
import com.finaxis.platform.payments.application.checkoff.CreditingMode
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.util.UUID
import kotlin.test.assertFailsWith

/** What crediting one member of an employer's payment leaves behind (#581): one posting, once. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class CheckoffEffectsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val requests = PaymentRequests(mockMvc, codec)
        private val checkoff = CheckoffRequests(requests, context, dsl)

        @Test
        fun `a member is credited with everything it posts, once, or not at all`() {
            val at = checkoff.month()
            checkoff.employee(at, "0001", "100")
            checkoff.schedule(at)
            val file = with(requests) { checkoff.remitted(at, "0001,150").id() }
            val payment = checkoff.pay(at, "150")
            with(requests) { checkoff.submit(at, file, payment).expect(200) }
            val line = with(requests) { checkoff.lines(at, file).single().id() }

            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    credit(at, payment, line) { error("The last step failed.") }
                }
            }
            // The loan's part and what is held for the member.
            val effects = mapOf("journal_entry" to 2L, "receipt" to 1L, "credited line" to 1L)
            atomicity(at).assertLeavesNoTrace(effects) { credit(at, payment, line) }
            atomicity(at).assertLeavesNoTrace(emptyMap()) { credit(at, payment, line) }
        }

        /** Credits [line] in a posting transaction of its own, as the job does, then [last]. */
        private fun credit(
            at: Month,
            payment: UUID,
            line: UUID,
            last: () -> Unit = {},
        ) {
            val tenant = at.receiver.tenant
            val receipt = checkNotNull(bean<ReceiptStore>().find(tenant.id, payment))
            actingFor(tenant.id, tenant.maker, receipt.branchId) {
                bean<PostingTransactions>().run("Crediting a line") {
                    bean<CheckoffLineCrediting>().credit(
                        receipt,
                        PaymentActor(tenant.maker, tenant.id),
                        line,
                        CreditingMode.PAY,
                    )
                    last()
                }
            }
        }

        private fun atomicity(at: Month): FinancialTransactionAtomicityFixture {
            val organisation = at.receiver.tenant.id
            return FinancialTransactionAtomicityFixture(
                dsl,
                bean<PlatformTransactionManager>(),
                listOf(
                    AtomicityProbe("journal_entry") {
                        it
                            .fetchCount(
                                JOURNAL_ENTRY,
                                JOURNAL_ENTRY.ORGANISATION_ID.eq(organisation),
                            ).toLong()
                    },
                    AtomicityProbe("receipt") {
                        it.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(organisation)).toLong()
                    },
                    AtomicityProbe("credited line") {
                        it
                            .fetchCount(
                                CHECKOFF_REMITTANCE_LINE,
                                CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID
                                    .eq(organisation)
                                    .and(CHECKOFF_REMITTANCE_LINE.RECEIPT_ID.isNotNull),
                            ).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        }

        private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)
    }
