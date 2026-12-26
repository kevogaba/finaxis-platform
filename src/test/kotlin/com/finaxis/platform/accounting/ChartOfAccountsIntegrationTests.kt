package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountFilter
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountWriteStore
import com.finaxis.platform.accounting.application.ListGlAccountsCommand
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ChartHierarchyPolicy
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.NormalBalance
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.jooq.tables.records.GlAccountRecord
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.TableField
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Chart-of-accounts behaviour against PostgreSQL.
 *
 * The rules here are enforced in three different places and this suite is what keeps them agreeing:
 * `V6` rejects a postable parent and a self-parent at the database, [ChartHierarchyPolicy] rejects
 * a parent that is not a header and an over-deep placement in the domain, and
 * [ChartOfAccountsService] is what reads the ancestry those domain rules need. A test that
 * exercised only the service would pass against a schema with no constraints at all. The rules
 * about *where* an account may sit and when it may move (#368) are
 * `ChartOfAccountsLifecycleRulesIntegrationTests`'s.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartOfAccountsIntegrationTests(
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val accountNames: GlAccountNameLookup,
    private val writes: GlAccountWriteStore,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a header and its postable child are created and read back`() {
        // The positive control for a class whose other assertions are rejections.
        val organisationId = tenants.createActiveOrganisation("coa-create", ACTOR_ID)

        val header = withRequestContext { chart.create(headerCommand(organisationId, "1000")) }
        assertEquals(GlAccountStatus.DRAFT, header.status, "create always lands in DRAFT")
        // A parent has to be approved before anything is placed under it (#368).
        activate(organisationId, header.id)
        val cash =
            withRequestContext {
                chart.create(postableCommand(organisationId, "1010", parent = header.id))
            }

        assertEquals(GlAccountStatus.DRAFT, cash.status)
        assertEquals(header.id, cash.parentAccountId)
        assertEquals(
            NormalBalance.DEBIT,
            cash.normalBalance,
            "an omitted normal balance is derived from the account class",
        )
        assertEquals(cash, accounts.findByCode(organisationId, AccountCode("1010")))
    }

    @Test
    fun `the ancestry of a deep account comes back in one bounded read`() {
        val organisationId = tenants.createActiveOrganisation("coa-ancestry", ACTOR_ID)
        val chain = headerChain(organisationId, depth = ChartHierarchyPolicy.MAX_DEPTH - 1)
        val leaf =
            withRequestContext {
                chart.create(postableCommand(organisationId, "9999", parent = chain.last().id))
            }

        val ancestry = withRequestContext { chart.ancestry(organisationId, leaf.id, ACTOR_ID) }

        assertEquals(
            chain.map { it.code },
            ancestry.map { it.code },
            "ancestry reads root-first and stops at the root",
        )
    }

    @Test
    fun `an approved root cannot be moved under its own grandchild`() {
        // chk_gl_account_not_own_parent covers the one-hop case, and ChartHierarchyPolicy covers
        // the longer cycle it cannot see (ChartHierarchyPolicyTests exercises it directly). Since
        // #368 no service path can reach that rule: a position is fixed once an account leaves
        // DRAFT, a DRAFT account has no children because a child needs an ACTIVE parent, and an
        // ACTIVE parent's ancestors are all ACTIVE. The attempt is refused earlier, and by name.
        val organisationId = tenants.createActiveOrganisation("coa-cycle", ACTOR_ID)
        val chain = headerChain(organisationId, depth = 3)

        val failure =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = organisationId,
                            actorId = ACTOR_ID,
                            accountId = chain.first().id,
                            parentAccountId = Patch.Set(chain.last().id),
                        ),
                    )
                }
            }

        assertEquals(ChartHierarchyPolicy.POSITION_FROZEN, failure.code)
        assertNull(accounts.findById(organisationId, chain.first().id)?.parentAccountId)
    }

    @Test
    fun `a postable account cannot be given children`() {
        val organisationId = tenants.createActiveOrganisation("coa-parent", ACTOR_ID)
        val postable = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.create(postableCommand(organisationId, "1011", parent = postable.id))
                }
            }

        assertEquals(ChartHierarchyPolicy.INVALID_PARENT, failure.code)
    }

    @Test
    fun `a parent in another tenant is not even visible`() {
        // The tenant predicate is on the lookup, not only on the write, so the failure is
        // "no such parent" rather than a constraint violation - the caller learns nothing about
        // another tenant's chart.
        val owner = tenants.createActiveOrganisation("coa-tenant-a", ACTOR_ID)
        val other = tenants.createActiveOrganisation("coa-tenant-b", ACTOR_ID)
        val header = withRequestContext { chart.create(headerCommand(owner, "1000")) }

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.create(postableCommand(other, "1010", parent = header.id))
                }
            }

        assertEquals(ChartHierarchyPolicy.INVALID_PARENT, failure.code)
    }

    @Test
    fun `a duplicate code is a conflict within a tenant and free across tenants`() {
        val first = tenants.createActiveOrganisation("coa-dup-a", ACTOR_ID)
        val second = tenants.createActiveOrganisation("coa-dup-b", ACTOR_ID)
        withRequestContext { chart.create(headerCommand(first, "1000")) }

        assertFailsWith<ConflictException> {
            withRequestContext { chart.create(headerCommand(first, "1000")) }
        }
        withRequestContext { chart.create(headerCommand(second, "1000")) }
    }

    @Test
    fun `a structural change is refused once the account has children`() {
        val organisationId = tenants.createActiveOrganisation("coa-immutable", ACTOR_ID)
        val header = activeHeader(organisationId, "1000")
        withRequestContext {
            chart.create(postableCommand(organisationId, "1010", parent = header.id))
        }

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = organisationId,
                            actorId = ACTOR_ID,
                            accountId = header.id,
                            code = AccountCode("1099"),
                        ),
                    )
                }
            }

        assertEquals(ChartHierarchyPolicy.IMMUTABLE, failure.code)
        assertEquals(
            AccountCode("1000"),
            accounts.findById(organisationId, header.id)?.code,
            "the refused change must not have been partially applied",
        )
    }

    @Test
    fun `listing is keyset paginated, bounded and tenant filtered`() {
        val organisationId = tenants.createActiveOrganisation("coa-page", ACTOR_ID)
        val other = tenants.createActiveOrganisation("coa-page-other", ACTOR_ID)
        (1..5).forEach {
            withRequestContext { chart.create(postableCommand(organisationId, "20$it")) }
        }
        withRequestContext { chart.create(postableCommand(other, "201")) }

        val first =
            withRequestContext {
                chart.list(ListGlAccountsCommand(organisationId, ACTOR_ID, pageSize = 2))
            }
        val second =
            withRequestContext {
                chart.list(
                    ListGlAccountsCommand(organisationId, ACTOR_ID, first.nextCursor, pageSize = 2),
                )
            }

        assertEquals(listOf("201", "202"), first.accounts.map { it.code.value })
        assertEquals(listOf("203", "204"), second.accounts.map { it.code.value })
        assertTrue(
            first.accounts.all { it.organisationId == organisationId },
            "another tenant's identical code must not appear in this page",
        )
        // The bound itself is asserted by `an over-large page is refused with a named code`; the
        // adapter no longer carries a second ceiling of its own to check here.
    }

    @Test
    fun `a search matches the start of a code or any part of a name, as plain characters`() {
        val organisationId = tenants.createActiveOrganisation("coa-search", ACTOR_ID)
        mapOf(
            "1000" to "Cash at bank",
            "10A0" to "Till",
            "1100" to "Petty cash",
            "2000" to "Savings 5%_fee",
            "3000" to "Share \\ capital",
        ).forEach { (code, name) ->
            withRequestContext {
                chart.create(postableCommand(organisationId, code).copy(name = name))
            }
        }
        val old =
            withRequestContext {
                chart.create(postableCommand(organisationId, "1900").copy(name = "Cash old"))
            }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, GlAccountStatus.CANCELLED.name)
            .where(GL_ACCOUNT.ID.eq(old.id))
            .execute()

        fun search(
            text: String,
            after: String? = null,
            size: Int? = null,
        ) = withRequestContext {
            chart.list(
                ListGlAccountsCommand(
                    organisationId = organisationId,
                    actorId = ACTOR_ID,
                    afterCode = after?.let(::AccountCode),
                    pageSize = size,
                    filter = GlAccountFilter(search = text),
                ),
            )
        }.accounts.map { it.code.value }

        assertEquals(listOf("1000", "1100"), search("CASH"), "any part of a name, any case")
        assertEquals(listOf("1000", "10A0"), search(" 10 "), "the start of a code, trimmed")
        assertEquals(listOf("10A0"), search("10a"))
        assertEquals(emptyList(), search("00"), "not the middle of a code")
        assertEquals(listOf("2000"), search("5%_"), "a wildcard is an ordinary character")
        assertEquals(emptyList(), search("c%h"))
        listOf("1_0", "1%0").forEach { assertEquals(emptyList(), search(it), "in a code too") }
        assertEquals(listOf("3000"), search("e \\ c"))
        assertEquals(listOf("1100"), search("cash", after = "1000", size = 1))
        listOf("x", "\uD83D\uDE00").forEach { character ->
            assertEquals(emptyList(), search(character.repeat(100)), "100 characters are allowed")
        }
        listOf("", "   ", "x".repeat(101)).forEach { text ->
            val refused = assertFailsWith<InvalidRequestException> { search(text) }
            assertEquals("invalid_parameter", refused.code)
        }
    }

    @Test
    fun `the filters narrow the chart, combine, and leave a cancelled draft out`() {
        val organisationId = tenants.createActiveOrganisation("coa-filters", ACTOR_ID)
        mapOf(
            "1000" to AccountUsage.HEADER,
            "1010" to AccountUsage.POSTABLE,
            "1020" to AccountUsage.POSTABLE,
            "1030" to AccountUsage.POSTABLE,
        ).forEach { (code, usage) ->
            withRequestContext {
                chart.create(postableCommand(organisationId, code).copy(usage = usage))
            }
        }
        withRequestContext {
            chart.create(
                postableCommand(organisationId, "2000").copy(accountClass = AccountClass.LIABILITY),
            )
        }

        fun change(
            code: String,
            field: TableField<GlAccountRecord, String?>,
            value: String,
        ) = dsl
            .update(GL_ACCOUNT)
            .set(field, value)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ACCOUNT_CODE.eq(code))
            .execute()
        change("1010", GL_ACCOUNT.STATUS, GlAccountStatus.ACTIVE.name)
        change("1020", GL_ACCOUNT.BALANCE_WATCH, BalanceWatchKind.SUSPENSE.name)
        change("1020", GL_ACCOUNT.CURRENCY_CODE, "USD")
        change("1030", GL_ACCOUNT.STATUS, GlAccountStatus.CANCELLED.name)

        fun codes(filter: GlAccountFilter) =
            withRequestContext {
                chart.list(ListGlAccountsCommand(organisationId, ACTOR_ID, filter = filter))
            }.accounts.map { it.code.value }

        assertEquals(listOf("1010"), codes(GlAccountFilter(status = GlAccountStatus.ACTIVE)))
        assertEquals(
            listOf("1000", "1020", "2000"),
            codes(GlAccountFilter(status = GlAccountStatus.DRAFT)),
        )
        assertEquals(emptyList(), codes(GlAccountFilter(status = GlAccountStatus.CANCELLED)))
        assertEquals(
            listOf("2000"),
            codes(GlAccountFilter(accountClass = AccountClass.LIABILITY)),
        )
        assertEquals(listOf("1000"), codes(GlAccountFilter(usage = AccountUsage.HEADER)))
        assertEquals(listOf("1020"), codes(GlAccountFilter(currencyCode = "USD")))
        assertEquals(
            listOf("1020"),
            codes(GlAccountFilter(balanceWatch = BalanceWatchKind.SUSPENSE)),
        )
        assertEquals(
            emptyList(),
            codes(GlAccountFilter(status = GlAccountStatus.ACTIVE, currencyCode = "USD")),
            "every filter given must match",
        )
    }

    @Test
    fun `an account is named for its own tenant only`() {
        val organisationId = tenants.createActiveOrganisation("coa-names", ACTOR_ID)
        val other = tenants.createActiveOrganisation("coa-names-other", ACTOR_ID)
        val account = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }

        assertEquals(
            mapOf(account.id to GlAccountName("1010", "Account 1010")),
            accountNames.find(organisationId, listOf(account.id, account.id)),
        )
        assertEquals(emptyMap(), accountNames.find(other, listOf(account.id)))
        assertEquals(emptyMap(), accountNames.find(organisationId, emptyList()))
    }

    @Test
    fun `every entry point is permission gated`() {
        // The actor exists and has a membership, but holds no role in this organisation. Without
        // the checks the reads and writes below would all succeed.
        val organisationId = tenants.createActiveOrganisation("coa-permission", ACTOR_ID)
        val account = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { chart.create(headerCommand(organisationId, "1000", STRANGER)) }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { chart.get(organisationId, account.id, STRANGER) }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                chart.update(
                    UpdateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = STRANGER,
                        accountId = account.id,
                        name = "Renamed by a stranger",
                    ),
                )
            }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { chart.ancestry(organisationId, account.id, STRANGER) }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                chart.list(ListGlAccountsCommand(organisationId, STRANGER))
            }
        }
    }

    @Test
    fun `the optimistic lock rejects a write from a stale snapshot`() {
        // Tested at the store, because that is where the guarantee lives: ChartOfAccountsService
        // re-reads before every write, so a stale snapshot can only reach the database through the
        // port. An earlier revision incremented row_version without ever comparing it, which is a
        // counter, not a lock - the second writer would have won silently.
        val organisationId = tenants.createActiveOrganisation("coa-stale", ACTOR_ID)
        val account = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }
        val stale = requireNotNull(accounts.findById(organisationId, account.id))

        assertTrue(writes.update(stale.copy(name = "First writer"), ACTOR_ID))
        assertFalse(
            writes.update(stale.copy(name = "Second writer"), ACTOR_ID),
            "a write from a snapshot whose row version has moved must not land",
        )
        assertEquals("First writer", accounts.findById(organisationId, account.id)?.name)
    }

    @Test
    fun `the edit path cannot write the status, so it cannot bypass approval`() {
        // The claim the class KDoc makes, asserted against the port rather than trusted. The
        // update statement writes every editable column; if `status` were among them, an edit begun
        // before an approval committed would write the pre-approval status back and silently
        // un-approve the account while its transition log still recorded the approval.
        val organisationId = tenants.createActiveOrganisation("coa-status-untouched", ACTOR_ID)
        val account = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }
        activate(organisationId, account.id)
        val active = requireNotNull(accounts.findById(organisationId, account.id))

        assertTrue(
            writes.update(
                active.copy(status = GlAccountStatus.DRAFT, name = "Renamed"),
                ACTOR_ID,
            ),
        )

        val reread = requireNotNull(accounts.findById(organisationId, account.id))
        assertEquals("Renamed", reread.name, "the editable field must have been written")
        assertEquals(
            GlAccountStatus.ACTIVE,
            reread.status,
            "the status must be untouched even when the caller supplies a different one",
        )
    }

    @Test
    fun `a child below the deepest level the chart allows is refused`() {
        // The depth bound is measured over both sides of a placement. Only the parent's side is
        // reachable through the service now that a draft has no subtree to carry with it;
        // ChartHierarchyPolicyTests measures the subtree's side directly.
        val organisationId = tenants.createActiveOrganisation("coa-depth", ACTOR_ID)
        val full = headerChain(organisationId, depth = ChartHierarchyPolicy.MAX_DEPTH)

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.create(postableCommand(organisationId, "9999", parent = full.last().id))
                }
            }

        assertEquals(ChartHierarchyPolicy.TOO_DEEP, failure.code)
        assertNull(accounts.findByCode(organisationId, AccountCode("9999")))
    }

    @Test
    fun `a draft still moves under an approved parent, so the rules are not simply stricter`() {
        // Guards the rules above against being satisfied by refusing every move.
        val organisationId = tenants.createActiveOrganisation("coa-move-ok", ACTOR_ID)
        val chain = headerChain(organisationId, depth = ChartHierarchyPolicy.MAX_DEPTH - 2)
        val leaf = withRequestContext { chart.create(headerCommand(organisationId, "9000")) }

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR_ID,
                    accountId = leaf.id,
                    parentAccountId = Patch.Set(chain.last().id),
                ),
            )
        }

        assertEquals(chain.last().id, accounts.findById(organisationId, leaf.id)?.parentAccountId)
    }

    @Test
    fun `a header cannot take manual entries`() {
        // chk_gl_account_manual_posting is a CHECK constraint in V6. Reaching it means a client
        // gets an untranslated 500 instead of a named refusal, while every other chart rule is
        // refused with a stable code.
        val organisationId = tenants.createActiveOrganisation("coa-flags", ACTOR_ID)

        val header =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.create(
                        headerCommand(organisationId, "3000").copy(manualPostingAllowed = true),
                    )
                }
            }
        assertEquals("accounting.gl_account_header_not_postable", header.code)
    }

    @Test
    fun `a contra account is stored on the side opposite its class`() {
        // The command has no normalBalance to disagree with, so this asserts the derivation end to
        // end: the contra flag is what the caller sets, and both the derived property and the
        // generated column come back inverted. The previous shape of this rule let a caller pass
        // isContraAccount = true with no balance and get the class-implied side, because the
        // service defaulted it and the schema's disjunctive CHECK did not object.
        val organisationId = tenants.createActiveOrganisation("coa-contra", ACTOR_ID)

        val ordinary = withRequestContext { chart.create(postableCommand(organisationId, "1010")) }
        val contra =
            withRequestContext {
                chart.create(
                    postableCommand(organisationId, "1900").copy(isContraAccount = true),
                )
            }

        assertEquals(AccountClass.ASSET, contra.accountClass, "a contra asset is still an asset")
        assertEquals(NormalBalance.DEBIT, ordinary.normalBalance)
        assertEquals(NormalBalance.CREDIT, contra.normalBalance)
        assertEquals(
            "CREDIT",
            dsl
                .select(GL_ACCOUNT.NORMAL_BALANCE)
                .from(GL_ACCOUNT)
                .where(GL_ACCOUNT.ID.eq(contra.id))
                .fetchOne(GL_ACCOUNT.NORMAL_BALANCE),
            "the generated column and the derived property must agree",
        )
    }

    @Test
    fun `an account can be moved back to the root of the chart`() {
        // parentAccountId = null used to mean "leave the parent alone", so this was unreachable and
        // a child could never become a root. Patch.Set(null) is the assignment; Patch.Unchanged is
        // the omission.
        val organisationId = tenants.createActiveOrganisation("coa-unparent", ACTOR_ID)
        val header = activeHeader(organisationId, "1000")
        val child =
            withRequestContext {
                chart.create(postableCommand(organisationId, "1010", parent = header.id))
            }

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR_ID,
                    accountId = child.id,
                    parentAccountId = Patch.Set(null),
                ),
            )
        }
        assertNull(accounts.findById(organisationId, child.id)?.parentAccountId)

        // And the omission still means "unchanged", which is the half a naive fix breaks.
        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR_ID,
                    accountId = child.id,
                    parentAccountId = Patch.Set(header.id),
                ),
            )
        }
        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR_ID,
                    accountId = child.id,
                    name = "Renamed only",
                ),
            )
        }
        assertEquals(header.id, accounts.findById(organisationId, child.id)?.parentAccountId)
    }

    @Test
    fun `an over-large page is refused with a named code, not an IllegalArgumentException`() {
        val organisationId = tenants.createActiveOrganisation("coa-page-bound", ACTOR_ID)

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.list(ListGlAccountsCommand(organisationId, ACTOR_ID, pageSize = 10_000))
                }
            }

        assertEquals("accounting.gl_account_invalid_page_size", failure.code)
    }

    @Test
    fun `a duplicate code loses at the unique index with the published conflict, not a 500`() {
        // The findByCode precheck is a courtesy. Two requests can both see the code as free, and
        // the loser then hits uq_gl_account_organisation_code. Untranslated that surfaces as an
        // infrastructure exception - a 500 - for a case the contract publishes as a conflict, so
        // the database has to be the authority and its violation has to be mapped.
        val organisationId = tenants.createActiveOrganisation("coa-dup-race", ACTOR_ID)

        // Write the row directly so the precheck cannot see it, which is what a lost race looks
        // like from inside the service: findByCode returned nothing, and the insert still collides.
        dsl
            .insertInto(GL_ACCOUNT)
            .set(GL_ACCOUNT.IS_MONETARY, false)
            .set(GL_ACCOUNT.ORGANISATION_ID, organisationId)
            .set(GL_ACCOUNT.ACCOUNT_CODE, "1010")
            .set(GL_ACCOUNT.ACCOUNT_NAME, "Already there")
            .set(GL_ACCOUNT.ACCOUNT_CLASS, "ASSET")
            .set(GL_ACCOUNT.ACCOUNT_USAGE, "POSTABLE")
            .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
            .set(GL_ACCOUNT.STATUS, "ACTIVE")
            .set(GL_ACCOUNT.CREATED_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
            .execute()

        val failure =
            assertFailsWith<ConflictException> {
                withRequestContext { chart.create(postableCommand(organisationId, "1010")) }
            }

        assertEquals("accounting.gl_account_duplicate_code", failure.code)
    }

    /**
     * Creates [depth] nested header accounts, root first, each the child of the previous, and
     * approves each before the next is placed under it: a parent has to be `ACTIVE` (#368).
     */
    private fun headerChain(
        organisationId: UUID,
        depth: Int,
        prefix: String = "",
    ): List<GlAccount> =
        (1..depth).fold(emptyList()) { chain, level ->
            chain +
                activeHeader(
                    organisationId,
                    "$prefix${level}000",
                    parent = chain.lastOrNull()?.id,
                )
        }

    /** A header created through the service and then approved, so it can be a parent. */
    private fun activeHeader(
        organisationId: UUID,
        code: String,
        parent: UUID? = null,
    ): GlAccount {
        val created =
            withRequestContext {
                chart.create(
                    headerCommand(organisationId, code, parent = parent),
                )
            }
        activate(organisationId, created.id)
        return created.copy(status = GlAccountStatus.ACTIVE)
    }

    /**
     * Marks an account active by writing the status directly.
     *
     * The lifecycle FSM that would do this properly is issue #38's, one branch above. These
     * assertions are about what the edit path does to an already-active account, not about how it
     * became active.
     */
    private fun activate(
        organisationId: UUID,
        accountId: UUID,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, GlAccountStatus.ACTIVE.name)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .and(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .execute()
    }

    private fun headerCommand(
        organisationId: UUID,
        code: String,
        actorId: UUID = ACTOR_ID,
        parent: UUID? = null,
    ) = CreateGlAccountCommand(
        organisationId = organisationId,
        actorId = actorId,
        code = AccountCode(code),
        name = "Header $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.HEADER,
        parentAccountId = parent,
    )

    private fun postableCommand(
        organisationId: UUID,
        code: String,
        parent: UUID? = null,
    ) = CreateGlAccountCommand(
        organisationId = organisationId,
        actorId = ACTOR_ID,
        code = AccountCode(code),
        name = "Account $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        parentAccountId = parent,
    )

    private companion object {
        /** The `V3` bootstrap administrator: `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** A second bootstrap actor holding no role in the organisations created here. */
        val STRANGER: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
    }
}
