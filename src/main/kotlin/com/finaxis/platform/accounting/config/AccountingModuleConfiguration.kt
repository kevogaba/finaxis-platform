package com.finaxis.platform.accounting.config

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.adapter.outbound.context.RequestContextAccountingLookup
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeGuard
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.FunctionalCurrencyLock
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.PostingPeriodResolver
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.DeclaredRateChecks
import com.finaxis.platform.accounting.application.ledger.DefaultPostingService
import com.finaxis.platform.accounting.application.ledger.InterBranchGate
import com.finaxis.platform.accounting.application.ledger.JournalNumberAllocator
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.JournalStore
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingLegResolver
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.SettlementCarryingReader
import com.finaxis.platform.accounting.application.mapping.AccountMappingResolver
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.opening.OpeningDetailRegistry
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.port.outbound.PostingMetadataLookup
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.reconciliation.SubledgerProofProviderRegistry
import com.finaxis.platform.accounting.application.rules.PostingRuleStore
import com.finaxis.platform.accounting.application.rules.RuleBackedPostingLegResolver
import com.finaxis.platform.common.audit.AuditService
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.retry.annotation.EnableRetry
import java.time.Clock

/**
 * Single wiring point for the accounting module.
 *
 * Adapters that a unit test needs to construct directly - the context lookup - stay free of
 * Spring stereotypes and are declared here. Adapters that only ever exist as beans carry
 * `@Component` instead; `PostgresProofSnapshot` is one.
 *
 * State which of the two an adapter is when adding it. An earlier revision of this KDoc claimed
 * *all* accounting adapters were stereotype-free while `PostgresProofSnapshot` already carried
 * `@Component`, and a follower of that rule would ship a port with no bean at all - which broke
 * context startup platform-wide once already.
 *
 * The two transaction beans are not declared here on purpose.
 * [com.finaxis.platform.accounting.application.ledger.SerializablePostingTransaction] and
 * [PostingTransactionBoundary] carry `@Service`, because the Kotlin Spring plugin opens annotated
 * classes for subclass proxying and a `@Bean`-constructed class with no stereotype stays `final` -
 * which would leave `@Transactional` on the first of them as advice that never runs.
 *
 * `@EnableRetry` sits here rather than on the application-wide configuration. The retry advisor's
 * pointcut is annotation-driven, so there is no platform-wide blast radius either way, but keeping
 * it beside its one user keeps `com.finaxis.platform.config` free of a dependency it does not use -
 * the same reason `@EnableWebSecurity` lives in `iam` and `@EnableJdbcAuditing` in
 * `common.persistence`. The explicit `order` is written even though nothing depends on it:
 * [PostingTransactionBoundary] carries no transaction advice, so retry-outside-transaction is
 * structural rather than a matter of advisor precedence. It is recorded so that the intent survives
 * a future refactor that puts `@Retryable` and `@Transactional` back on one method, where the
 * numeric order would suddenly be the only thing standing between the design and silently never
 * retrying a serialization failure raised by `COMMIT`.
 */
@Configuration(proxyBeanMethods = false)
@EnableRetry(order = Ordered.LOWEST_PRECEDENCE - 1)
class AccountingModuleConfiguration {
    /**
     * The one adapter allowed to read the ambient request context, serving both ports over it:
     * [AccountingContextLookup] for the tenant, branch and actor, and [PostingMetadataLookup] for
     * the request id a posting records as lineage.
     *
     * Declared by its concrete type rather than as two beans, because two bean methods returning
     * one stateless instance are still two bean *definitions*, and by-type injection of
     * [PostingMetadataLookup] then fails as ambiguous even though both would resolve to the same
     * object. One bean is also the truthful shape: there is one thread-local reader here, exactly
     * as `RequestContextAccountingLookup` claims.
     */
    @Bean
    fun accountingContextLookup(): RequestContextAccountingLookup = RequestContextAccountingLookup()

    /**
     * Resolves and locks the fiscal period a posting commits into.
     *
     * Declared here rather than annotated `@Service` because it is constructed directly by unit
     * tests with fakes, and because it and [fiscalPeriodStateChangeGuard] had to become beans in
     * the same change as their [FiscalPeriodStateStore] adapter — a bean without one broke
     * context startup platform-wide once already.
     */
    @Bean
    fun postingPeriodResolver(
        periods: FiscalPeriodStateStore,
        businessDates: AccountingBusinessDateLookup,
        controls: AccountingControls,
        auditService: AuditService,
        clock: Clock,
    ) = PostingPeriodResolver(periods, businessDates, controls, auditService, clock)

    /** Serialization point issue #39's period close and reopen must go through. */
    @Bean
    fun fiscalPeriodStateChangeGuard(periods: FiscalPeriodStateStore) =
        FiscalPeriodStateChangeGuard(periods)

    /** The inter-branch decisions of a posting across branches (#519, ADR 0061 B2). */
    @Bean
    fun interBranchGate(
        permissions: AccountingPermissionGuard,
        accounts: GlAccountStore,
    ) = InterBranchGate(permissions, accounts)

    /**
     * The one place a journal is created. Declared here rather than annotated `@Service` because
     * unit tests construct it directly with fakes, and because the engine and its stores became
     * beans in the same change as the `V7` tables they write.
     */
    @Suppress("LongParameterList")
    @Bean
    fun postingEngine(
        contextLookup: AccountingContextLookup,
        metadata: PostingMetadataLookup,
        tenants: AccountingTenantLookup,
        currency: FunctionalCurrencyLock,
        periods: PostingPeriodResolver,
        accounts: GlAccountStore,
        journals: JournalStore,
        journalReads: JournalReadStore,
        numbers: JournalNumberAllocator,
        clock: Clock,
        snapshots: SnapshotIsolationGuard,
        rateChecks: DeclaredRateChecks,
        interBranch: InterBranchGate,
        telemetry: AccountingTelemetry,
        carrying: SettlementCarryingReader,
    ) = PostingEngine(
        contextLookup,
        metadata,
        tenants,
        currency,
        periods,
        accounts,
        journals,
        journalReads,
        numbers,
        clock,
        snapshots,
        rateChecks,
        interBranch,
        telemetry,
        carrying,
    )

    /**
     * The accounting telemetry (ADR 0052): the one object that writes accounting meters and
     * observations. Declared here, rather than in the observability package, because Spring hands
     * it the two registries and this is the only place their types are named. Those are the
     * Micrometer types the rule test allow-lists for this file as wiring, not as a writer.
     */
    @Bean
    fun accountingTelemetry(
        registry: MeterRegistry,
        observations: ObservationRegistry,
    ): AccountingTelemetry = AccountingTelemetry(registry, observations)

    /**
     * Resolves a product module's intent against the rule version effective on the posting date.
     * Declared here rather than annotated, like the engine, so the resolver the engine and the
     * dry run share is visibly one bean.
     */
    @Bean
    fun postingLegResolver(
        rules: PostingRuleStore,
        tenants: AccountingTenantLookup,
        mappings: AccountMappingResolver,
    ): PostingLegResolver = RuleBackedPostingLegResolver(rules, tenants, mappings)

    /**
     * The sub-ledger proof providers, validated once at startup.
     *
     * Declared here rather than annotated because its whole purpose is to be constructed with the
     * full set of providers and refuse a malformed or contested registration before anything runs;
     * a bean method is where Spring hands that set over. An empty list is legitimate - no product
     * module exists yet - and a control class with no provider is reported per run.
     */
    @Bean
    fun subledgerProofProviderRegistry(providers: List<SubledgerProofProvider>) =
        SubledgerProofProviderRegistry(providers)

    /**
     * The opening-batch detail providers (#520, ADR 0061 B5), validated once at startup: one
     * provider per control class. Declared as a bean method for the same reason as the proof
     * registry above; an empty list is legitimate, and a batch that names a control class then
     * waits for the product that owns it.
     */
    @Bean
    fun openingDetailRegistry(providers: List<OpeningSubledgerDetail>) =
        OpeningDetailRegistry(providers)

    /**
     * Refuses accounting and business-date meters that carry a tag key outside the allow-list and
     * caps each key's distinct values (ADR 0052, decision 2). Spring Boot applies every
     * [com.finaxis.platform.accounting.config.AccountingObservabilityGuard] bean to the registry.
     * Declared here, not on a property, because no `management.*` property restricts tag keys;
     * the evidence is in the guard's KDoc.
     */
    @Bean
    fun accountingObservabilityGuard(): AccountingObservabilityGuard =
        AccountingObservabilityGuard()

    /** The public posting API product modules consume. */
    @Bean
    fun postingService(
        engine: PostingEngine,
        resolver: PostingLegResolver,
        reversals: JournalReversalService,
        boundary: PostingTransactionBoundary,
    ): PostingService = DefaultPostingService(engine, resolver, reversals, boundary)
}
