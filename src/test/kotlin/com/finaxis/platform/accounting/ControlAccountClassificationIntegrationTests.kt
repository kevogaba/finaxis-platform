package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlAccountReconciliationFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A control account's classification against PostgreSQL (#46): it is created through the chart
 * service, a manual-posting or header control account is refused, and a tenant has at most one per
 * sub-ledger class.
 *
 * Split out of [ControlAccountReconciliationIntegrationTests] (#405), which keeps the proof run,
 * over the same fixture and application context.
 *
 * No test here reaches the sub-ledger provider, so this class injects no [FakeSavingsLedger] and
 * resets none; a test added here that runs a proof must inject the fake and reset it before each
 * test, as the other split classes do.
 */
@Import(
    PostgresTestConfiguration::class,
    ControlAccountReconciliationTestProviders::class,
)
@SpringBootTest
// Makes no request; this only shares the context of
// ReconciliationApiIntegrationTests.
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ControlAccountClassificationIntegrationTests(
    private val chart: ChartOfAccountsService,
    reconciliation: ControlAccountReconciliationService,
    dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        ControlAccountReconciliationFixture(
            dsl,
            engine,
            postings,
            reconciliation,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    @Test
    fun `a control account is created through the chart service, classification enforced`() {
        val tenant = fx.provisionTenant("control-classify")

        // SHARE_CAPITAL rather than SAVINGS_DEPOSITS: the fixture already gave this tenant its one
        // deposits control account, and a tenant has at most one control account per class.
        val control =
            withRequestContext {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = MAKER,
                        code = AccountCode("2110"),
                        name = "Member share capital control",
                        accountClass = AccountClass.EQUITY,
                        usage = AccountUsage.POSTABLE,
                        isControlAccount = true,
                        controlSubledgerKind = ControlSubledgerKind.SHARE_CAPITAL,
                    ),
                )
            }
        assertTrue(control.isControlAccount)
        assertEquals(ControlSubledgerKind.SHARE_CAPITAL, control.controlSubledgerKind)

        // A control account can never take a manual entry, and a header can never be one.
        val manual =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    chart.create(
                        CreateGlAccountCommand(
                            organisationId = tenant.organisationId,
                            actorId = MAKER,
                            code = AccountCode("2101"),
                            name = "Bad control",
                            accountClass = AccountClass.LIABILITY,
                            usage = AccountUsage.POSTABLE,
                            manualPostingAllowed = true,
                            isControlAccount = true,
                            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_INVALID, manual.code)
        assertFailsWith<InvalidOperationException> {
            withRequestContext {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = MAKER,
                        code = AccountCode("2102"),
                        name = "Header control",
                        accountClass = AccountClass.LIABILITY,
                        usage = AccountUsage.HEADER,
                        isControlAccount = true,
                        controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                    ),
                )
            }
        }
    }

    @Test
    fun `a tenant has at most one control account per sub-ledger class`() {
        val tenant = fx.provisionTenant("control-one-per-class")

        val second =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    chart.create(
                        CreateGlAccountCommand(
                            organisationId = tenant.organisationId,
                            actorId = MAKER,
                            code = AccountCode("2199"),
                            name = "Second deposits control",
                            accountClass = AccountClass.LIABILITY,
                            usage = AccountUsage.POSTABLE,
                            isControlAccount = true,
                            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_DUPLICATE, second.code)

        // Another class is free, because the query a provider answers names the class.
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = tenant.organisationId,
                    actorId = MAKER,
                    code = AccountCode("3100"),
                    name = "Share capital control",
                    accountClass = AccountClass.EQUITY,
                    usage = AccountUsage.POSTABLE,
                    isControlAccount = true,
                    controlSubledgerKind = ControlSubledgerKind.SHARE_CAPITAL,
                ),
            )
        }
    }
}
