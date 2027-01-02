package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.common.web.idempotency.IdempotencyReplayHandler
import com.finaxis.platform.common.web.idempotency.IdempotencyReplayResponse
import com.finaxis.platform.creditrisk.adapter.inbound.web.CreditRiskCaller
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.deposits.adapter.inbound.web.DepositCaller
import com.finaxis.platform.deposits.application.opening.DepositOpeningImportService
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import com.finaxis.platform.iam.application.profile.UserProfileService
import com.finaxis.platform.iam.application.selection.AuthSelectionService
import com.finaxis.platform.lending.adapter.inbound.web.LendingCaller
import com.finaxis.platform.lending.application.opening.LoanOpeningImportService
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lifecycle.FoundationCaller
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.adapter.inbound.web.CallerContextResolver
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapService
import com.finaxis.platform.lifecycle.application.UserProvisioningService
import com.finaxis.platform.member.adapter.inbound.web.MemberCaller
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.payments.adapter.inbound.web.PaymentCaller
import com.finaxis.platform.payments.application.checkoff.CheckoffCrediting
import com.finaxis.platform.payments.application.query.ActorOnRecord
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.HeldForAdmission
import com.finaxis.platform.payments.application.reconciliation.StatementMatching
import com.finaxis.platform.regulatory.adapter.inbound.web.RegulatoryCaller
import com.finaxis.platform.regulatory.application.query.RegulatoryActor
import com.finaxis.platform.shares.adapter.inbound.web.ShareCaller
import com.finaxis.platform.shares.application.imports.ShareOpeningImportService
import com.finaxis.platform.shares.application.query.ShareActor
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.AccessTarget
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaCodeUnit
import com.tngtech.archunit.core.domain.JavaMethod
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods
import org.springframework.context.annotation.Bean
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod

/**
 * The ADR 0030 decision 6 rules, as ArchUnit rules over any set of imported classes, so
 * `PermissionFreeReadRuleTests` can run each against the production code and against a violating
 * fixture. Classes are selected by package and name, never by a list of production types, so a
 * class added tomorrow is held to the rule with no edit here.
 */
internal object ReadGateRules {
    /**
     * Reads a `@GetMapping` handler may call without the marker, keyed by fully qualified class
     * and method, each with where its authorisation lives.
     */
    val UNMARKED_GET_ALLOWLIST: Set<String> =
        setOf(
            // The caller's own profile, assembled from the authenticated principal plus two
            // reads keyed by that principal's own membership: its role grants by scope (all
            // ACTIVE branches, read fresh) and its direct overrides. It is gated only by the
            // route's `@PreAuthorize("hasAuthority('iam.profile.read')")`; the principal itself
            // is built by the security configuration, which matches the JWT subject, the
            // membership, the organisation and the branch. The service makes no permission
            // check of its own: it discloses only the caller's own grants (finding recorded in
            // ADR 0030, open items).
            "${UserProfileService::class.java.name}.profile",
            // The organisations and branches the authenticated subject itself may select; the
            // lookup is keyed by that subject (the membership), not by a permission code.
            "${AuthSelectionService::class.java.name}.availableOrganisations",
            "${AuthSelectionService::class.java.name}.availableBranches",
        )

    /** The work that acts for the person a stored row names; each says whose act it finishes. */
    val ACTS_ON_RECORD: Set<String> =
        setOf(
            // Credits what a statement shows, for the person who uploaded it (#579).
            StatementMatching::class.java.name,
            // Credits an employer's list, for whoever approved it (#581).
            CheckoffCrediting::class.java.name,
            // Uses what is held, for the officer the member module admits for (#583).
            HeldForAdmission::class.java.name,
        )

    /**
     * Platform types a web adapter may depend on although they are interfaces, beans or services
     * that cannot authorise, each with why. A value type, a command, a result, an annotation and a
     * governed `*Service` (one that depends on a `*PermissionGuard` or declares a `@GatedRead`
     * method) need no entry. Ten entries today, all found by running the rule on the real code.
     */
    val WEB_DEPENDENCY_ALLOWLIST: Set<String> =
        setOf(
            // Web infrastructure the controllers need to serialise and replay a response: they
            // read nothing from the application.
            ApiJsonCodec::class.java.name,
            IdempotencyReplayHandler::class.java.name,
            IdempotencyReplayResponse::class.java.name,
            // The three identity services of `/auth`: they work on the authenticated principal and
            // the subject's own memberships, so they ask no permission code. The selection routes
            // authorise by membership; the two reads are on the GET allowlist above;
            // ActiveOrganisationContextService is only the session store the replay handler uses.
            ActiveOrganisationContextService::class.java.name,
            AuthSelectionService::class.java.name,
            UserProfileService::class.java.name,
            // The accounting equivalent of CallerContextResolver, which accounting may not reach
            // (AccountingBoundaryRuleTests). It is the module's one reader of the ambient caller
            // and reads nothing from the application, so each accounting controller builds its
            // commands from it (AccountingCallerContextRuleTests).
            AccountingContextLookup::class.java.name,
            // The accounting posting port, which the journal reversal route calls through its
            // joining entry `reverseInTransaction` (ADR 0051 decision 3). An interface with no
            // read of its own: the reversal is gated in `JournalReversalService`, which reconciles
            // the context first and then checks `journal.reverse` and every other control before
            // it reads or writes anything. What keeps `post` and `reverse` off the web is
            // `AccountingWebAdapterRuleTests`, not this entry.
            PostingService::class.java.name,
            // The sealed value a PATCH command carries to tell an absent field from an explicit
            // null (`Unchanged` or `Set`). An interface only so the two cases share a type: it
            // has no behaviour, reads nothing and is no port.
            Patch::class.java.name,
            // Loads a file into accounting's draft of the opening balances (#563). It asks before
            // anything else, but through accounting's port: `OpeningBatchDrafts.lockOwnDraft`
            // checks `opening_balance.prepare` and that the caller made the batch. A
            // `SharePermissionGuard` beside it would hold no rule of its own.
            ShareOpeningImportService::class.java.name,
            // The same for members' deposits and savings (#601).
            DepositOpeningImportService::class.java.name,
            // The same for the loans of the old books (#618).
            LoanOpeningImportService::class.java.name,
        )

    private const val WEB_ADAPTERS = "..adapter.inbound.web.."
    private const val QUERY_MARKER = ".application.query"
    private const val REPORTING_MARKER = ".application.reporting"
    private const val DEFAULT_ARGUMENTS_BRIDGE = "\$default"
    private const val READ_BACK_HELPER = "get.*AfterAuthorizedMutation"
    private const val ROOT_PACKAGE = "com.finaxis.platform"
    private const val REGULATORY_QUERY_PACKAGE = "com.finaxis.platform.regulatory.application.query"
    private const val MEMBER_QUERY_PACKAGE = "com.finaxis.platform.member.application.query"
    private const val PAYMENTS_QUERY_PACKAGE = "com.finaxis.platform.payments.application.query"
    private const val DEPOSITS_QUERY_PACKAGE = "com.finaxis.platform.deposits.application.query"
    private const val CREDITRISK_QUERY_PACKAGE =
        "com.finaxis.platform.creditrisk.application.query"
    private const val LENDING_QUERY_PACKAGE = "com.finaxis.platform.lending.application.query"
    private const val SHARES_QUERY_PACKAGE = "com.finaxis.platform.shares.application.query"
    private val BOOTSTRAP_SERVICE: String = InitialAdministratorBootstrapService::class.java.name
    private val SYSTEM_RUN_ENTRY_POINTS = setOf("inviteAsSystem", "approveAsSystem")
    private val COMMON_PACKAGES =
        listOf(
            "com.finaxis.platform.common.audit",
            "com.finaxis.platform.common.transitions",
            "com.finaxis.platform.common.persistence",
        )

    /** Only the line-order check uses a name, to tell a store read from any other bean call. */
    private val PORT_NAME =
        Regex(".*(Store|Queries|Repository|Reader|Query|Lookup|Source|Persistence)")

    /** No method named like the five deleted permission-free read-backs. */
    fun noReadBackHelper(): ArchRule =
        noMethods()
            .should()
            .haveNameMatching(READ_BACK_HELPER)
            .because(
                "a mutation reads its result back through the gated query a GET uses (ADR 0030 " +
                    "decision 6); the permission-free helpers are deleted and stay deleted",
            )

    /** Calls and method references from a web adapter reach only marked query-service methods. */
    fun webAdaptersCallOnlyGatedQueryMethods(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(WEB_ADAPTERS)
            .should()
            .accessTargetWhere(
                access("a query-service method that is not marked @GatedRead") {
                    isQueryService(it.targetOwner) && callable(it) && !isGated(it)
                },
            ).because("a web adapter may read only through a method that authorises its caller")

    /**
     * Every GET handler (`@GetMapping`, or `@RequestMapping` for GET on the method or its class)
     * and every `@BodyCarriedRead` handler,
     * with the helpers and callable references of its own class, calls an application service or
     * bean only through a marked method, or one named in [UNMARKED_GET_ALLOWLIST].
     */
    fun getHandlersCallOnlyGatedApplicationMethods(): ArchRule =
        methods()
            .that(
                object : DescribedPredicate<JavaMethod>("are GET handlers") {
                    override fun test(input: JavaMethod): Boolean = isGetHandler(input)
                },
            ).and()
            .areDeclaredInClassesThat()
            .resideInAPackage(WEB_ADAPTERS)
            .should(
                condition("call application services only through @GatedRead methods") {
                    method,
                    events,
                    ->
                    ungatedServiceCalls(method).forEach {
                        events.add(
                            SimpleConditionEvent.violated(
                                method,
                                "${method.fullName} calls ${it.targetOwner.simpleName}." +
                                    "${it.target.name}: not @GatedRead and not allowlisted",
                            ),
                        )
                    }
                },
            )

    /**
     * A marked query method names the caller, so the check it makes is the caller's own.
     *
     * Two shapes are accepted, one per package. A query service in
     * `com.finaxis.platform.regulatory.application.query` (#513, ADR 0060) cannot take lifecycle's
     * `FoundationCaller` (regulatory does not depend on lifecycle), so its marked method must take
     * a [RegulatoryActor] as its FIRST parameter, and check it through `RegulatoryPermissionGuard`
     * before any read, as the reporting packages do. A bare `UUID` named `actorId` is refused: its
     * value could come from a path or a body, where a `RegulatoryActor` only comes from
     * [regulatoryActorsAreBuiltOnlyByTheCaller]. This rule proves that the actor is the first
     * parameter, not that the guard is called with it: the guard call's position is proved only by
     * [gatedMethodsAuthoriseBeforeReading], which proves that a guard call comes first. A member
     * query (#532) likewise takes a [MemberActor] first, built by `MemberCaller` only
     * ([memberActorsAreBuiltOnlyByTheCaller]), and a share query (#553) a [ShareActor], built by
     * `ShareCaller` only ([shareActorsAreBuiltOnlyByTheCaller]), and a payment query (#568) a
     * [PaymentActor], built by `PaymentCaller` only ([paymentActorsAreBuiltOnlyByTheCaller]), and a
     * deposit query (#587) a [DepositActor], built by `DepositCaller` only
     * ([depositActorsAreBuiltOnlyByTheCaller]), and a lending query (#606) a [LendingActor], built
     * by `LendingCaller` only ([lendingActorsAreBuiltOnlyByTheCaller]), and a credit risk query
     * (#625) a [CreditRiskActor], built by `CreditRiskCaller` only
     * ([creditRiskActorsAreBuiltOnlyByTheCaller]).
     * Every other `..application.query..` service takes a `FoundationCaller`.
     * [gatedMethodsAuthoriseBeforeReading] still applies to both.
     */
    fun gatedQueryMethodsTakeTheCaller(): ArchRule =
        methods()
            .that()
            .areAnnotatedWith(GatedRead::class.java)
            .and()
            .areDeclaredInClassesThat()
            .resideInAPackage("..application.query..")
            .should(
                condition("take a FoundationCaller, or their module's own actor first") {
                    method,
                    events,
                    ->
                    val takesCaller =
                        when {
                            isQueryOf(method, REGULATORY_QUERY_PACKAGE) -> {
                                takesFirst(method, RegulatoryActor::class.java)
                            }

                            isQueryOf(method, MEMBER_QUERY_PACKAGE) -> {
                                takesFirst(method, MemberActor::class.java)
                            }

                            isQueryOf(method, PAYMENTS_QUERY_PACKAGE) -> {
                                takesFirst(method, PaymentActor::class.java)
                            }

                            isQueryOf(method, DEPOSITS_QUERY_PACKAGE) -> {
                                takesFirst(method, DepositActor::class.java)
                            }

                            isQueryOf(method, LENDING_QUERY_PACKAGE) -> {
                                takesFirst(method, LendingActor::class.java)
                            }

                            isQueryOf(method, CREDITRISK_QUERY_PACKAGE) -> {
                                takesFirst(method, CreditRiskActor::class.java)
                            }

                            isQueryOf(method, SHARES_QUERY_PACKAGE) -> {
                                takesFirst(method, ShareActor::class.java)
                            }

                            else -> {
                                method.rawParameterTypes.any {
                                    it.isAssignableTo(FoundationCaller::class.java)
                                }
                            }
                        }
                    if (!takesCaller) {
                        events.add(
                            SimpleConditionEvent.violated(
                                method,
                                "${method.fullName} is @GatedRead but takes no caller",
                            ),
                        )
                    }
                },
            )

    /** A marked method asks a guard (or a marked delegate) before it touches a port. */
    fun gatedMethodsAuthoriseBeforeReading(): ArchRule =
        methods()
            .that()
            .areAnnotatedWith(GatedRead::class.java)
            .should(
                condition("authorise before reading") { method, events ->
                    if (!method.modifiers.contains(JavaModifier.ABSTRACT)) {
                        authorisationFailure(method)?.let {
                            val reason = "${method.fullName} $it"
                            events.add(SimpleConditionEvent.violated(method, reason))
                        }
                    }
                },
            )

    /** An implementation of a marked method carries the marker itself, and so is checked. */
    fun implementationsOfGatedMethodsAreGated(): ArchRule =
        methods()
            .should(
                condition("carry @GatedRead when implementing one") { method, events ->
                    val synthetic =
                        method.modifiers.contains(JavaModifier.SYNTHETIC) ||
                            method.modifiers.contains(JavaModifier.BRIDGE)
                    if (!synthetic &&
                        !method.isAnnotatedWith(GatedRead::class.java) &&
                        overridesGated(method)
                    ) {
                        events.add(
                            SimpleConditionEvent.violated(
                                method,
                                "${method.fullName} implements a @GatedRead method unmarked",
                            ),
                        )
                    }
                },
            )

    /**
     * A web adapter depends on a type from the application or `common` packages only if it is a
     * `*Service` (governed by the call rules), a plain value (neither a Spring bean nor an
     * interface: a command, result, DTO or enum), or in [WEB_DEPENDENCY_ALLOWLIST]. So a store, a
     * reader class, a `@Component`, a resolver or a port of any name is refused, whatever it is
     * called and wherever it lives.
     */
    fun webAdaptersDependOnlyOnServicesAndValues(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(WEB_ADAPTERS)
            .should()
            .dependOnClassesThat(
                object : DescribedPredicate<JavaClass>(
                    "a bean or interface that is not a service",
                ) {
                    override fun test(input: JavaClass): Boolean = isRestrictedDependency(input)
                },
            ).because("reads go through a gated service, never around it to a bean or port")

    /** The bootstrap has no permission check of its own, so no web adapter may start it. */
    fun webAdaptersNeverStartTheBootstrap(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(WEB_ADAPTERS)
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName(BOOTSTRAP_SERVICE)
            .because("bootstrap(organisationId) checks no permission; only a service starts it")

    /** Only the bootstrap service starts a system-run invitation or approval (calls and refs). */
    fun onlyBootstrapRunsAsSystem(): ArchRule =
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the bootstrap service itself") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, BOOTSTRAP_SERVICE) &&
                            !isOrNestedIn(input, UserProvisioningService::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a system-run invitation or approval") {
                    it.targetOwner.isEquivalentTo(UserProvisioningService::class.java) &&
                        it.target.name in SYSTEM_RUN_ENTRY_POINTS
                },
            ).because(
                "inviteAsSystem and approveAsSystem ask no actor permission: only the " +
                    "initial-administrator bootstrap may use them",
            )

    /** SystemActor passes every guard, so a web adapter never names it. */
    fun webAdaptersNeverUseTheSystemActor(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(WEB_ADAPTERS)
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName(SystemActor::class.java.name)
            .because("SystemActor passes every permission guard; a controller must never act as it")

    /**
     * A [RegulatoryActor] is built from the authenticated request by `RegulatoryCaller` only, the
     * regulatory counterpart of [callersAreBuiltOnlyByTheResolver]: no other class may call its
     * constructor or copy it, so a regulatory query's actor cannot be built from request input.
     * `RegulatoryCaller` is the one class that reads the ambient request for it; the rule covers
     * all production code, not only web adapters, since a copy elsewhere would be enough.
     */
    fun regulatoryActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, RegulatoryCaller::class.java.name) &&
                            !isOrNestedIn(input, RegulatoryActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a RegulatoryActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(RegulatoryActor::class.java)
                },
            ).because("a regulatory read's actor must come from the authenticated request only")

    /**
     * A [MemberActor] is built from the authenticated request by `MemberCaller` only, so neither
     * the person nor the tenant of a member read or write can come from request input.
     */
    fun memberActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, MemberCaller::class.java.name) &&
                            !isOrNestedIn(input, MemberActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a MemberActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(MemberActor::class.java)
                },
            ).because("a member operation's actor must come from the authenticated request only")

    /** A [ShareActor] is built from the authenticated request by `ShareCaller` only (#553). */
    fun shareActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, ShareCaller::class.java.name) &&
                            !isOrNestedIn(input, ShareActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a ShareActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(ShareActor::class.java)
                },
            ).because("a share operation's actor must come from the authenticated request only")

    /** A [DepositActor] is built from the authenticated request by `DepositCaller` only (#587). */
    fun depositActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, DepositCaller::class.java.name) &&
                            !isOrNestedIn(input, DepositActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a DepositActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(DepositActor::class.java)
                },
            ).because("a deposit operation's actor must come from the authenticated request only")

    /** A [LendingActor] is built from the authenticated request by `LendingCaller` only (#606). */
    fun lendingActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, LendingCaller::class.java.name) &&
                            !isOrNestedIn(input, LendingActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a LendingActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(LendingActor::class.java)
                },
            ).because("a lending operation's actor must come from the authenticated request only")

    /**
     * A [CreditRiskActor] is built from the authenticated request by `CreditRiskCaller` only
     * (#625).
     */
    fun creditRiskActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, CreditRiskCaller::class.java.name) &&
                            !isOrNestedIn(input, CreditRiskActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a CreditRiskActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(CreditRiskActor::class.java)
                },
            ).because(
                "a credit risk operation's actor must come from the authenticated request only",
            )

    /**
     * A [PaymentActor] is built from the authenticated request by `PaymentCaller` (#568), or by
     * [ActorOnRecord] for a job that finishes a stored act (#579, [onlyListedWorkActsOnRecord]).
     */
    fun paymentActorsAreBuiltOnlyByTheCaller(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not the caller or the actor") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, PaymentCaller::class.java.name) &&
                            !isOrNestedIn(input, ActorOnRecord::class.java.name) &&
                            !isOrNestedIn(input, PaymentActor::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a PaymentActor constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        it.targetOwner.isEquivalentTo(PaymentActor::class.java)
                },
            ).because("a payment operation's actor must come from the authenticated request only")

    /** Only the work listed in [ACTS_ON_RECORD] acts for the person a stored row names (#579). */
    fun onlyListedWorkActsOnRecord(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage("$ROOT_PACKAGE..")
            .and(
                object : DescribedPredicate<JavaClass>("are not listed work or the factory") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, ActorOnRecord::class.java.name) &&
                            ACTS_ON_RECORD.none { isOrNestedIn(input, it) }
                },
            ).should()
            .dependOnClassesThat()
            .areAssignableTo(ActorOnRecord::class.java)
            .because("an actor that no request authenticated comes from a stored row only")

    /** A caller is built from the authenticated request by `CallerContextResolver` only. */
    fun callersAreBuiltOnlyByTheResolver(): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(WEB_ADAPTERS)
            .and(
                object : DescribedPredicate<JavaClass>("are not the resolver") {
                    override fun test(input: JavaClass): Boolean =
                        !isOrNestedIn(input, CallerContextResolver::class.java.name)
                },
            ).should()
            .accessTargetWhere(
                access("a TenantCaller or PlatformCaller constructor or copy") {
                    (it.target.name == "<init>" || it.target.name.startsWith("copy")) &&
                        (
                            it.targetOwner.isEquivalentTo(TenantCaller::class.java) ||
                                it.targetOwner.isEquivalentTo(PlatformCaller::class.java)
                        )
                },
            ).because("a caller built from request input could name any actor")

    /** Calls into web-adapter-visible query services, for the non-vacuity test. */
    fun queryServiceCallsFromWebAdapters(classes: Iterable<JavaClass>): List<JavaAccess<*>> =
        classes
            .filter { it.packageName.contains(".adapter.inbound.web") }
            .flatMap { it.accessesFromSelf }
            .filter { isQueryService(it.targetOwner) && callable(it) }

    /** True when the call targets the system-run entry points (non-vacuity test). */
    fun isSystemRunEntryPoint(access: JavaAccess<*>): Boolean =
        access.targetOwner.isEquivalentTo(UserProvisioningService::class.java) &&
            access.target.name in SYSTEM_RUN_ENTRY_POINTS

    /** True for a method of the query package [root] or below. */
    private fun isQueryOf(
        method: JavaMethod,
        root: String,
    ): Boolean {
        val pkg = method.owner.packageName
        return pkg == root || pkg.startsWith("$root.")
    }

    /** True when the first parameter is [actor], not a bare id of any name. */
    private fun takesFirst(
        method: JavaMethod,
        actor: Class<*>,
    ): Boolean = method.rawParameterTypes.firstOrNull()?.isEquivalentTo(actor) == true

    private fun isQueryService(owner: JavaClass): Boolean {
        val pkg = owner.packageName
        val inQueryPackage = pkg.contains(QUERY_MARKER) || pkg.contains(REPORTING_MARKER)
        return (inQueryPackage && owner.simpleName.endsWith("Service")) ||
            owner.simpleName.endsWith("QueryService")
    }

    /** Where the GET rule looks for services and beans whose reads must be gated. */
    private fun inApplicationScope(candidate: JavaClass): Boolean {
        val pkg = candidate.packageName
        return pkg.startsWith(ROOT_PACKAGE) &&
            (pkg.contains(".application") || COMMON_PACKAGES.any { pkg.startsWith(it) })
    }

    /** Every platform type a web adapter could depend on: all but the web layer itself. */
    private fun inRestrictedPackage(candidate: JavaClass): Boolean {
        val pkg = candidate.packageName
        return pkg.startsWith(ROOT_PACKAGE) &&
            !pkg.contains(".adapter.inbound.web")
    }

    /**
     * A Spring bean: meta-annotated `@Component`, or the return type of a `@Bean` method (a type a
     * configuration class builds carries no stereotype of its own).
     */
    private fun isBean(candidate: JavaClass): Boolean =
        candidate.isMetaAnnotatedWith(Component::class.java) ||
            candidate.methodsWithReturnTypeOfSelf.any { it.isAnnotatedWith(Bean::class.java) }

    private fun isServiceLike(candidate: JavaClass): Boolean =
        candidate.isAnnotatedWith(Service::class.java) || candidate.simpleName.endsWith("Service")

    /**
     * A `*Service` is trusted only when it can authorise: it depends on a `*PermissionGuard`, or
     * declares a `@GatedRead` method. One that does neither (an engine, an audit writer, the
     * identity services) is a plain dependency like any other bean, and needs an allowlist entry.
     */
    private fun isGovernedService(candidate: JavaClass): Boolean =
        isServiceLike(candidate) &&
            (
                candidate.methods.any { it.isAnnotatedWith(GatedRead::class.java) } ||
                    candidate.directDependenciesFromSelf.any { isGuard(it.targetClass) }
            )

    /** A service or any other bean of the application or `common` packages: its reads are gated. */
    private fun isApplicationService(owner: JavaClass): Boolean =
        inApplicationScope(owner) && (isServiceLike(owner) || isBean(owner))

    private fun isRestrictedDependency(candidate: JavaClass): Boolean {
        val plain = !isServiceLike(candidate) && (candidate.isInterface || isBean(candidate))
        val ungovernedService = isServiceLike(candidate) && !isGovernedService(candidate)
        return inRestrictedPackage(candidate) &&
            !candidate.isAnnotation &&
            !isGuard(candidate) &&
            candidate.name !in WEB_DEPENDENCY_ALLOWLIST &&
            (plain || ungovernedService)
    }

    private fun isGetHandler(method: JavaMethod): Boolean {
        val own = method.tryGetAnnotationOfType(RequestMapping::class.java).orElse(null)
        val onClass = method.owner.tryGetAnnotationOfType(RequestMapping::class.java).orElse(null)
        return when {
            method.isAnnotatedWith(GetMapping::class.java) ||
                method.isAnnotatedWith(BodyCarriedRead::class.java) -> {
                true
            }

            own == null -> {
                false
            }

            own.method.isEmpty() -> {
                onClass == null || onClass.method.isEmpty() || RequestMethod.GET in onClass.method
            }

            else -> {
                RequestMethod.GET in own.method
            }
        }
    }

    private fun member(access: JavaAccess<*>): JavaCodeUnit? =
        (access.target as AccessTarget.CodeUnitAccessTarget).resolveMember().orElse(null)

    private fun callable(access: JavaAccess<*>): Boolean =
        access.target is AccessTarget.CodeUnitAccessTarget && access.target.name != "<init>"

    /** Every overload of the target (a `$default` bridge counts as its base) is marked. */
    private fun isGated(access: JavaAccess<*>): Boolean {
        val name = access.target.name.removeSuffix(DEFAULT_ARGUMENTS_BRIDGE)
        val overloads = access.targetOwner.allMethods.filter { it.name == name }
        return overloads.isNotEmpty() && overloads.all { it.isAnnotatedWith(GatedRead::class.java) }
    }

    private fun ungatedServiceCalls(handler: JavaMethod): List<JavaAccess<*>> {
        val seen = mutableSetOf<JavaMethod>()
        val found = mutableListOf<JavaAccess<*>>()
        val pending = ArrayDeque(listOf(handler))
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            pending.addAll(nestedReferenceMethods(current, handler))
            current.accessesFromSelf.filter { callable(it) }.forEach { access ->
                val member = member(access)
                if (access.targetOwner == handler.owner && member is JavaMethod) {
                    pending.add(member)
                } else if (isUngatedServiceAccess(access)) {
                    found += access
                }
            }
        }
        return found
    }

    /** A callable reference compiles to a nested class: its methods are what will be called. */
    private fun nestedReferenceMethods(
        current: JavaMethod,
        handler: JavaMethod,
    ): List<JavaMethod> =
        current.accessesFromSelf
            .map { it.targetOwner }
            .filter { it != handler.owner && isOrNestedIn(it, handler.owner.name) }
            .flatMap { it.methods }

    private fun isUngatedServiceAccess(access: JavaAccess<*>): Boolean =
        isApplicationService(access.targetOwner) && !isGated(access) && !allowlisted(access)

    private fun allowlisted(access: JavaAccess<*>): Boolean {
        val method = access.target.name.removeSuffix(DEFAULT_ARGUMENTS_BRIDGE)
        return "${access.targetOwner.name}.$method" in UNMARKED_GET_ALLOWLIST
    }

    private fun overridesGated(method: JavaMethod): Boolean {
        val owner = method.owner
        val supertypes = owner.allRawSuperclasses + owner.allRawInterfaces
        val signature = method.rawParameterTypes.map { it.name }
        return supertypes.any { type ->
            type.methods.any {
                it.name == method.name &&
                    it.rawParameterTypes.map { p -> p.name } == signature &&
                    it.isAnnotatedWith(GatedRead::class.java)
            }
        }
    }

    /**
     * Null when the method is authorised before it reads; otherwise why not. Follows calls inside
     * the method's own class in line order, depth first, and stops at the first guard call (any
     * `*PermissionGuard`, or a marked delegate, which this same rule verifies in turn) or the first
     * store or query port call, whichever the method makes first.
     */
    private fun authorisationFailure(method: JavaMethod): String? =
        when (firstTerminal(method, mutableSetOf())) {
            Terminal.GUARD -> null
            Terminal.PORT -> "reads a store or query port before it asks a permission guard"
            null -> "never reaches a permission guard"
        }

    private enum class Terminal { GUARD, PORT }

    private fun firstTerminal(
        method: JavaMethod,
        visited: MutableSet<JavaMethod>,
    ): Terminal? {
        if (!visited.add(method)) return null
        val inOrder = method.accessesFromSelf.filter { callable(it) }.sortedBy { it.lineNumber }
        inOrder.forEach { access ->
            val owner = access.targetOwner
            val member = member(access)
            val terminal =
                when {
                    isGuard(owner) || member?.isAnnotatedWith(GatedRead::class.java) == true -> {
                        Terminal.GUARD
                    }

                    isNamedPort(owner) -> {
                        Terminal.PORT
                    }

                    owner == method.owner && member is JavaMethod -> {
                        firstTerminal(member, visited)
                    }

                    else -> {
                        null
                    }
                }
            if (terminal != null) return terminal
        }
        return null
    }

    /**
     * Name-based on purpose: every guard is `PermissionGuard`, `AuditPermissionGuard`,
     * `AccountingPermissionGuard`..., and the name is the one thing they share. A class named like
     * one that does not guard would pass, so the name is also reviewed.
     */
    private fun isGuard(owner: JavaClass): Boolean =
        owner.allRawInterfaces.plus(owner).any { it.simpleName.endsWith("PermissionGuard") }

    /**
     * For the line-order check only: an interface or bean that reads or stores, told apart from
     * the other beans a method calls by its name. It decides nothing about what a web adapter may
     * depend on; that is [isRestrictedDependency], which uses no name.
     */
    private fun isNamedPort(candidate: JavaClass): Boolean =
        inApplicationScope(candidate) &&
            (candidate.isInterface || isBean(candidate)) &&
            !isServiceLike(candidate) &&
            (candidate.simpleName.matches(PORT_NAME) || candidate.packageName.contains(".port"))

    private fun isOrNestedIn(
        candidate: JavaClass,
        outerName: String,
    ): Boolean = candidate.name == outerName || candidate.name.startsWith("$outerName\$")

    private fun access(
        description: String,
        matches: (JavaAccess<*>) -> Boolean,
    ): DescribedPredicate<JavaAccess<*>> =
        object : DescribedPredicate<JavaAccess<*>>(description) {
            override fun test(input: JavaAccess<*>): Boolean = matches(input)
        }

    private fun condition(
        description: String,
        check: (JavaMethod, ConditionEvents) -> Unit,
    ): ArchCondition<JavaMethod> =
        object : ArchCondition<JavaMethod>(description) {
            override fun check(
                item: JavaMethod,
                events: ConditionEvents,
            ) = check(item, events)
        }
}
