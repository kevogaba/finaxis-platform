package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An account's one currency and its designation, as the chart of accounts states them (`V48`,
 * #122, ADR 0050 decisions 1, 6 and 10).
 *
 * The schema half (the backfill, the composite keys, the shape `CHECK`s and the partial unique
 * index) is `AccountCurrencySchemaIntegrationTests`'; these prove the rules only the service can
 * state, because they read the organisation's functional currency or the rest of the chart: an
 * omitted currency is the functional one, an explicit one must be a settlement currency, it moves
 * only while `DRAFT`, a control account, an income or expense account and the `FX_ROUNDING`
 * account are functional, one live account per tenant holds a designation (a cancelled one frees
 * it), the index's own refusal is the same named conflict, and the `FX_ROUNDING` account is never
 * deactivated.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class GlAccountCurrencyIntegrationTests(
    private val chart: ChartOfAccountsService,
    private val lifecycle: GlAccountLifecycleService,
    private val accounts: GlAccountStore,
    private val dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = AccountingSchemaFixture(jdbcTemplate)
    private val transactions = TransactionTemplate(transactionManager)
    private val probe = LockOverlapProbe(dsl)

    @Test
    fun `an omitted currency is the functional currency and an explicit one is kept`() {
        val organisationId = organisation("default")

        val functional = create(organisationId, "1000")
        val foreign = create(organisationId, "1001", currencyCode = "USD")

        assertEquals(FUNCTIONAL, functional.currencyCode)
        assertEquals(FUNCTIONAL, storedCurrency(organisationId, functional.id))
        assertEquals("USD", foreign.currencyCode)
        assertEquals("USD", storedCurrency(organisationId, foreign.id))
        assertEquals("USD", accounts.findById(organisationId, foreign.id)?.currencyCode)
    }

    @Test
    fun `a currency nothing settles in is refused on create and amend, writing nothing`() {
        val organisationId = organisation("invalid")
        val draft = create(organisationId, "1000")

        for (code in listOf("ABC", "XXX", "XAU")) {
            val created =
                assertFailsWith<InvalidOperationException> {
                    create(organisationId, "1999", currencyCode = code)
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, created.code, code)
            val amended =
                assertFailsWith<InvalidOperationException> {
                    amend(organisationId, draft.id) { it.copy(currencyCode = code) }
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, amended.code, code)
        }

        assertEquals(1, dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.ORGANISATION_ID.eq(organisationId)))
        assertEquals(FUNCTIONAL, storedCurrency(organisationId, draft.id))
    }

    @Test
    fun `the currency changes while the account is a draft and is frozen once approved`() {
        val organisationId = organisation("frozen")
        val account = create(organisationId, "1000")

        val amended = amend(organisationId, account.id) { it.copy(currencyCode = "EUR") }
        assertEquals("EUR", amended.currencyCode)
        assertEquals("EUR", storedCurrency(organisationId, account.id))
        approve(organisationId, account.id)

        val refused =
            assertFailsWith<ApplicationException> {
                amend(organisationId, account.id) { it.copy(currencyCode = "USD") }
            }
        assertEquals(NOT_AMENDABLE, refused.code)
        assertEquals("EUR", storedCurrency(organisationId, account.id))

        // Naming the currency it already has is not a change, and the name still moves.
        val renamed =
            amend(organisationId, account.id) { it.copy(currencyCode = "EUR", name = "Renamed") }
        assertEquals("Renamed", renamed.name)
        assertEquals("EUR", renamed.currencyCode)
    }

    @Test
    fun `a control account is refused outside the functional currency, created or amended`() {
        val organisationId = organisation("control")

        val created =
            assertFailsWith<InvalidOperationException> {
                create(
                    organisationId,
                    "1200",
                    currencyCode = "USD",
                    control = ControlSubledgerKind.LOAN_PRINCIPAL,
                )
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_CURRENCY_NOT_FUNCTIONAL, created.code)
        assertNull(accounts.findByCode(organisationId, AccountCode("1200")))

        val foreign = create(organisationId, "1201", currencyCode = "USD")
        val amended =
            assertFailsWith<InvalidOperationException> {
                amend(organisationId, foreign.id) {
                    it.copy(
                        isControlAccount = true,
                        controlSubledgerKind = Patch.Set(ControlSubledgerKind.LOAN_PRINCIPAL),
                    )
                }
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_CURRENCY_NOT_FUNCTIONAL, amended.code)

        // And a functional control account, or one moved to the functional currency, is admitted.
        val control =
            amend(organisationId, foreign.id) {
                it.copy(
                    currencyCode = FUNCTIONAL,
                    isControlAccount = true,
                    controlSubledgerKind = Patch.Set(ControlSubledgerKind.LOAN_PRINCIPAL),
                )
            }
        assertTrue(control.isControlAccount)
        assertEquals(FUNCTIONAL, control.currencyCode)
        val moved =
            assertFailsWith<InvalidOperationException> {
                amend(organisationId, foreign.id) { it.copy(currencyCode = "USD") }
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_CURRENCY_NOT_FUNCTIONAL, moved.code)
    }

    @Test
    fun `an income or expense account is refused outside the functional currency`() {
        val organisationId = organisation("profit-and-loss")

        for ((code, accountClass) in listOf("4000" to INCOME, "5000" to EXPENSE)) {
            val created =
                assertFailsWith<InvalidOperationException>("$accountClass") {
                    create(
                        organisationId,
                        code,
                        accountClass = accountClass,
                        currencyCode = "USD",
                    )
                }
            assertEquals(
                PostingErrorCodes.PROFIT_AND_LOSS_ACCOUNT_CURRENCY_NOT_FUNCTIONAL,
                created.code,
            )
        }
        assertEquals(0, dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.ORGANISATION_ID.eq(organisationId)))

        // A functional draft cannot be moved out of the functional currency either...
        val expense = create(organisationId, "6000", accountClass = AccountClass.EXPENSE)
        val amended =
            assertFailsWith<InvalidOperationException> {
                amend(organisationId, expense.id) { it.copy(currencyCode = "USD") }
            }
        assertEquals(
            PostingErrorCodes.PROFIT_AND_LOSS_ACCOUNT_CURRENCY_NOT_FUNCTIONAL,
            amended.code,
        )
        assertEquals(FUNCTIONAL, storedCurrency(organisationId, expense.id))

        // ...while a balance-sheet account, where a foreign transaction is recorded, may be.
        for ((code, accountClass) in listOf("1100" to AccountClass.ASSET, "2100" to LIABILITY)) {
            val foreign = create(organisationId, code, accountClass, currencyCode = "USD")
            assertEquals("USD", foreign.currencyCode)
        }
    }

    @Test
    fun `the FX-rounding designation needs a manual postable P&L account in functional`() {
        val organisationId = organisation("shape")
        val refusals =
            listOf(
                Shape(AccountClass.ASSET),
                Shape(AccountClass.LIABILITY),
                Shape(AccountClass.EQUITY),
                Shape(AccountClass.EXPENSE, usage = AccountUsage.HEADER, manual = false),
                Shape(AccountClass.EXPENSE, manual = false),
                Shape(AccountClass.EXPENSE, currencyCode = "USD"),
                Shape(AccountClass.INCOME, currencyCode = "EUR"),
            )
        refusals.forEachIndexed { index, shape ->
            val failure =
                assertFailsWith<InvalidOperationException>(shape.toString()) {
                    create(
                        organisationId,
                        "${5100 + index}",
                        accountClass = shape.accountClass,
                        usage = shape.usage,
                        manual = shape.manual,
                        currencyCode = shape.currencyCode,
                        designation = GlAccountDesignation.FX_ROUNDING,
                    )
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, failure.code, "$shape")
        }
        assertEquals(0, dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.ORGANISATION_ID.eq(organisationId)))

        val rounding = createRounding(organisationId, "5900")
        assertEquals(GlAccountDesignation.FX_ROUNDING, rounding.designation)
        assertEquals(
            GlAccountDesignation.FX_ROUNDING,
            accounts.findById(organisationId, rounding.id)?.designation,
        )

        // Amending the draft out of its shape is refused the same way; removing the designation
        // first is not.
        val moved =
            assertFailsWith<InvalidOperationException> {
                amend(organisationId, rounding.id) { it.copy(currencyCode = "USD") }
            }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, moved.code)
        val plain = amend(organisationId, rounding.id) { it.copy(designation = Patch.Set(null)) }
        assertNull(plain.designation)
        assertNull(accounts.findById(organisationId, rounding.id)?.designation)
    }

    @Test
    fun `one live account per tenant holds the designation, and a cancelled one frees it`() {
        val organisationId = organisation("taken")
        val other = organisation("taken-other")
        val first = createRounding(organisationId, "5900")

        val created =
            assertFailsWith<ConflictException> { createRounding(organisationId, "5901") }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, created.code)
        assertTrue("5900" in created.safeDetail, created.safeDetail)
        val plain =
            create(
                organisationId,
                "5902",
                accountClass = AccountClass.EXPENSE,
                manual = true,
            )
        val amended =
            assertFailsWith<ConflictException> {
                amend(organisationId, plain.id) {
                    it.copy(designation = Patch.Set(GlAccountDesignation.FX_ROUNDING))
                }
            }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, amended.code)
        // Re-stating its own designation is not a conflict with itself.
        amend(organisationId, first.id) {
            it.copy(designation = Patch.Set(GlAccountDesignation.FX_ROUNDING), name = "Rounding")
        }

        // Another tenant is not counted.
        createRounding(other, "5900")

        withRequestContext {
            lifecycle.cancelStranded(command(organisationId, first.id, checker(), "Author left"))
        }
        assertEquals(GlAccountStatus.CANCELLED, accounts.findById(organisationId, first.id)?.status)
        val successor =
            amend(organisationId, plain.id) {
                it.copy(designation = Patch.Set(GlAccountDesignation.FX_ROUNDING))
            }
        assertEquals(GlAccountDesignation.FX_ROUNDING, successor.designation)
    }

    @Test
    fun `a designation the index refuses after the service looked is still the named conflict`() {
        val organisationId = organisation("race")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val (holder, creation) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val holder =
                    executor.submit {
                        transactions.executeWithoutResult {
                            schema.insertAccount(
                                organisationId,
                                "5800",
                                accountClass = "EXPENSE",
                                manualPostingAllowed = true,
                                status = "DRAFT",
                                designation = "FX_ROUNDING",
                            )
                            holderPid.set(probe.currentBackendPid())
                            held.countDown()
                            assertTrue(release.await(LATCH_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(LATCH_SECONDS, TimeUnit.SECONDS))

                // The service's own look finds nothing (the holder has not committed), so the
                // insert parks on uq_gl_account_designation behind it and fails when it commits.
                val creation = executor.submit<GlAccount> { createRounding(organisationId, "5801") }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                holder to creation
            }

        holder.get(FUTURE_SECONDS, TimeUnit.SECONDS)
        val failure = failureOf(creation)
        assertTrue(failure is ConflictException, failure.toString())
        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, failure.code)
        assertNull(accounts.findByCode(organisationId, AccountCode("5801")))
    }

    @Test
    fun `the FX-rounding account cannot be deactivated`() {
        val organisationId = organisation("deactivate")
        val rounding = createRounding(organisationId, "5900")
        approve(organisationId, rounding.id)

        val refused =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    lifecycle.deactivate(command(organisationId, rounding.id, MAKER, "Retiring"))
                }
            }

        assertEquals(PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE, refused.code)
        assertTrue("5900" in refused.safeDetail, refused.safeDetail)
        assertEquals(GlAccountStatus.ACTIVE, accounts.findById(organisationId, rounding.id)?.status)

        // The rule is the designation, not the shape: the same account without it deactivates.
        val plain =
            create(organisationId, "5901", accountClass = AccountClass.EXPENSE, manual = true)
        approve(organisationId, plain.id)
        withRequestContext {
            lifecycle.deactivate(command(organisationId, plain.id, MAKER, "Retiring"))
        }
        assertEquals(GlAccountStatus.INACTIVE, accounts.findById(organisationId, plain.id)?.status)
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** One refused `FX_ROUNDING` shape; the defaults are the admitted one. */
    private data class Shape(
        val accountClass: AccountClass,
        val usage: AccountUsage = AccountUsage.POSTABLE,
        val manual: Boolean = true,
        val currencyCode: String? = null,
    )

    private fun organisation(label: String): UUID {
        val organisationId = tenants.createActiveOrganisation("gl-ccy-$label", MAKER)
        tenants.grantTenantAdmin(organisationId, checker())
        return organisationId
    }

    @Suppress("LongParameterList")
    private fun create(
        organisationId: UUID,
        code: String,
        accountClass: AccountClass = AccountClass.ASSET,
        usage: AccountUsage = AccountUsage.POSTABLE,
        manual: Boolean = false,
        currencyCode: String? = null,
        control: ControlSubledgerKind? = null,
        designation: GlAccountDesignation? = null,
    ): GlAccount =
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    code = AccountCode(code),
                    name = "Account $code",
                    accountClass = accountClass,
                    usage = usage,
                    manualPostingAllowed = manual,
                    isControlAccount = control != null,
                    controlSubledgerKind = control,
                    currencyCode = currencyCode,
                    designation = designation,
                ),
            )
        }

    private fun createRounding(
        organisationId: UUID,
        code: String,
    ): GlAccount =
        create(
            organisationId,
            code,
            accountClass = AccountClass.EXPENSE,
            manual = true,
            designation = GlAccountDesignation.FX_ROUNDING,
        )

    private fun amend(
        organisationId: UUID,
        accountId: UUID,
        change: (UpdateGlAccountCommand) -> UpdateGlAccountCommand,
    ): GlAccount =
        withRequestContext {
            chart.update(
                change(
                    UpdateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = MAKER,
                        accountId = accountId,
                    ),
                ),
            )
        }

    /** Submitted by [MAKER] and approved by [checker], so the account lands in `ACTIVE`. */
    private fun approve(
        organisationId: UUID,
        accountId: UUID,
    ) {
        withRequestContext { lifecycle.submit(command(organisationId, accountId, MAKER)) }
        withRequestContext { lifecycle.approve(command(organisationId, accountId, checker())) }
    }

    private fun command(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
        reason: String? = null,
    ) = GlAccountTransitionCommand(organisationId, accountId, actorId, reason)

    private fun storedCurrency(
        organisationId: UUID,
        accountId: UUID,
    ): String? =
        dsl
            .select(GL_ACCOUNT.CURRENCY_CODE)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ID.eq(accountId))
            .fetchOne(GL_ACCOUNT.CURRENCY_CODE)

    private fun failureOf(future: Future<*>): ApplicationException {
        val failure =
            assertFailsWith<ExecutionException> { future.get(FUTURE_SECONDS, TimeUnit.SECONDS) }
        return failure.cause as? ApplicationException
            ?: throw AssertionError("expected an application refusal", failure.cause)
    }

    /** A checker owned by this suite, so no seeded actor accumulates roles another test counts. */
    private fun checker(): UUID {
        val existing =
            dsl
                .select(USER_ACCOUNT.ID)
                .from(USER_ACCOUNT)
                .where(USER_ACCOUNT.USERNAME.eq(CHECKER_USERNAME))
                .fetchOne(USER_ACCOUNT.ID)
        if (existing != null) {
            return existing
        }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, CHECKER_USERNAME)
            .set(USER_ACCOUNT.EMAIL, "$CHECKER_USERNAME@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "GL Currency Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** `TenantAdminOrganisationFixture`'s organisations are Kenyan. */
        const val FUNCTIONAL = "KES"

        val INCOME = AccountClass.INCOME
        val EXPENSE = AccountClass.EXPENSE
        val LIABILITY = AccountClass.LIABILITY

        const val NOT_AMENDABLE = "accounting.gl_account_not_amendable"
        const val CHECKER_USERNAME = "gl.currency.checker"
        const val LATCH_SECONDS = 30L
        const val FUTURE_SECONDS = 60L
    }
}
