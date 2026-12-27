package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.memberboundary.MemberPathJoiner
import com.finaxis.platform.architecture.fixtures.memberboundary.MemberPortConsumer
import com.finaxis.platform.architecture.fixtures.memberboundary.MemberRecordWriter
import com.finaxis.platform.architecture.fixtures.memberboundary.MemberStoreConsumer
import com.finaxis.platform.architecture.fixtures.memberboundary.MemberTableReader
import com.finaxis.platform.architecture.fixtures.memberboundary.PayrollReader
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.dormancy.MemberDormancyMarker
import com.finaxis.platform.member.application.imports.MemberImportApply
import com.finaxis.platform.member.application.kyc.KycReviewSchedule
import com.finaxis.platform.member.domain.MemberTransition
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaFieldAccess
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Products ask the member module, never read it (ADR 0062 D10, #546). Outside `member` only its
 * base package and the `policy` and `check-off` named interfaces may be used, and no class may
 * touch a generated jOOQ type of a member-owned table. Modulith enforces the first for modules;
 * it does not see the second, since `jooq` is open to every module.
 *
 * Limits: a table named in raw SQL or through `DSL.table` leaves no type to see, and the check
 * that every table is listed scans only migrations named `V*__member_*.sql`.
 */
class MemberBoundaryRuleTests {
    private val fixtures by lazy { ClassFileImporter().importPackages(FIXTURE_PACKAGE) }

    @Test
    fun `only the member module reaches its internals and its tables`() {
        rules().forEach { it.check(ProductionClasses.all) }
    }

    @Test
    fun `only the entrance fee adapter reaches accounting`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform.member..")
            .and()
            .haveNameNotMatching(".*\\.LedgerMemberAdmissionFee(\\$.*)?")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("com.finaxis.platform.accounting..")
            .check(ProductionClasses.all)
    }

    @Test
    fun `only the daily job opens missing reviews`() {
        noClasses()
            .that()
            .haveNameNotMatching(".*\\.KycReviewDaily(\\$.*)?")
            .should()
            .callMethodWhere(opensMissingReviews)
            .check(ProductionClasses.all)
    }

    /**
     * Neither checks a permission: the job's authority is the approval it applies.
     * `MemberStateChange` names `IMPORT_ACTIVE` as a move into `ACTIVE` and takes none.
     */
    @Test
    fun `only the apply job applies an import, and only the import takes its transitions`() {
        noClasses()
            .that()
            .haveNameNotMatching(".*\\.ApplyMemberImportJob.*|.*\\.MemberImportApply(\\$.*)?")
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName(MemberImportApply::class.java.name)
            .check(ProductionClasses.all)
        noClasses()
            .that()
            .haveNameNotMatching(
                ".*\\.(MemberImportWriter|MemberLifecycle|MemberTransition|MemberStateChange)" +
                    "(\\$.*)?",
            ).should()
            .accessFieldWhere(anImportTransition)
            .check(ProductionClasses.all)
    }

    @Test
    fun `only the dormancy job makes a member dormant`() {
        noClasses()
            .that()
            .haveNameNotMatching(".*\\.MemberDormancy(Daily|Marker)(\\$.*)?")
            .should()
            .dependOnClassesThat()
            .areAssignableTo(MemberDormancyMarker::class.java)
            .check(ProductionClasses.all)
    }

    /** The port opens payroll numbers and names, and asks no permission (#575). */
    @Test
    fun `only payments reads the payroll of an employer`() {
        payrollRule().check(ProductionClasses.all)
        val refused = payrollRule().evaluate(fixtures).failureReport.details
        assertTrue(refused.isNotEmpty())
        assertTrue(refused.all { PayrollReader::class.simpleName!! in it }, "$refused")
    }

    @Test
    fun `the rules refuse each way in and leave a port consumer alone`() {
        val refused =
            rules()
                .flatMap { it.evaluate(fixtures).failureReport.details }
                .joinToString("\n")

        listOf(
            MemberStoreConsumer::class,
            MemberTableReader::class,
            MemberRecordWriter::class,
            MemberPathJoiner::class,
        ).forEach { assertTrue(it.simpleName!! in refused, "${it.simpleName}:\n$refused") }
        assertFalse(MemberPortConsumer::class.simpleName!! in refused, refused)
    }

    @Test
    fun `every guarded table is generated, and every member table is guarded`() {
        val generated =
            ProductionClasses.all
                .filter { it.packageName == TABLES_PACKAGE }
                .map { it.simpleName }
                .toSet()
        assertEquals(emptySet(), MEMBER_TABLE_TYPES - generated)

        val migrations =
            File(MIGRATIONS)
                .listFiles { file -> MEMBER_MIGRATION.matches(file.name) }
                .orEmpty()
        val created =
            migrations.flatMap { file ->
                CREATE_TABLE
                    .findAll(
                        file.readLines().filterNot { it.startsWith("--") }.joinToString("\n"),
                    ).map { it.groupValues[1] }
                    .toList()
            }
        assertTrue(created.size >= MEMBER_TABLE_TYPES.size, "The scan found only $created")
        assertEquals(
            emptyList(),
            (created - NOT_MEMBER_OWNED).filterNot { pascalCase(it) in MEMBER_TABLE_TYPES },
            "Add the new table's generated type to MEMBER_TABLE_TYPES",
        )
    }

    private fun payrollRule(): ArchRule =
        noClasses()
            .that()
            .resideOutsideOfPackages("$MEMBER_PACKAGE..", "com.finaxis.platform.payments..")
            .should()
            .dependOnClassesThat()
            .areAssignableTo(CheckOffPayroll::class.java)

    private fun rules(): List<ArchRule> =
        listOf(
            noClasses()
                .that(outsideTheModule)
                .should()
                .dependOnClassesThat(internalOrTable)
                .because(BECAUSE),
            noClasses()
                .that(outsideTheModule)
                .should()
                .callMethodWhere(returnsAMemberTable)
                .because(BECAUSE),
        )

    private val outsideTheModule =
        object : DescribedPredicate<JavaClass>("classes outside member and the generator") {
            override fun test(input: JavaClass) =
                !input.packageName.startsWith("$MEMBER_PACKAGE.") &&
                    input.packageName != MEMBER_PACKAGE &&
                    !input.packageName.startsWith(GENERATED_PACKAGE)
        }

    private val internalOrTable =
        object : DescribedPredicate<JavaClass>("member internals or member tables") {
            override fun test(input: JavaClass) =
                isMemberTableType(input) ||
                    (
                        input.packageName.startsWith("$MEMBER_PACKAGE.") &&
                            input.packageName !in NAMED_INTERFACES
                    )
        }

    /** It asks no permission: its authority is that it is the scheduled work. */
    private val opensMissingReviews =
        object : DescribedPredicate<JavaMethodCall>("a call of openMissing") {
            override fun test(input: JavaMethodCall) =
                input.target.name == "openMissing" &&
                    input.target.owner.name == KycReviewSchedule::class.java.name
        }

    private val anImportTransition =
        object : DescribedPredicate<JavaFieldAccess>("an import transition") {
            override fun test(input: JavaFieldAccess) =
                input.target.owner.name == MemberTransition::class.java.name &&
                    input.target.name.startsWith("IMPORT_")
        }

    private val returnsAMemberTable =
        object : DescribedPredicate<JavaMethodCall>("a method returning a member table") {
            override fun test(input: JavaMethodCall) = isMemberTableType(input.target.rawReturnType)
        }

    /**
     * A table, its record or a nested type of either, such as the `MemberPath` of a join. Matched
     * by name: the return type of a called method may be a stub that knows no enclosing class.
     */
    private fun isMemberTableType(type: JavaClass): Boolean {
        val outer = type.name.substringBefore('$')
        val name = outer.substringAfterLast('.')
        return when (outer.substringBeforeLast('.')) {
            TABLES_PACKAGE -> name in MEMBER_TABLE_TYPES
            "$TABLES_PACKAGE.records" -> name.removeSuffix("Record") in MEMBER_TABLE_TYPES
            else -> false
        }
    }

    private fun pascalCase(table: String) =
        table.split('_').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }

    private companion object {
        const val MEMBER_PACKAGE = "com.finaxis.platform.member"
        const val GENERATED_PACKAGE = "com.finaxis.platform.jooq"
        const val TABLES_PACKAGE = "com.finaxis.platform.jooq.tables"
        const val FIXTURE_PACKAGE =
            "com.finaxis.platform.architecture.fixtures.memberboundary"
        const val MIGRATIONS = "src/main/resources/db/migration"
        const val BECAUSE =
            "products ask the member module through its published ports and never read it"

        val NAMED_INTERFACES =
            setOf(
                "$MEMBER_PACKAGE.application.policy",
                "$MEMBER_PACKAGE.application.checkoff",
            )
        val MEMBER_MIGRATION = Regex("""V\d+__member_.*\.sql""")
        val CREATE_TABLE =
            Regex("""(?i)create\s+table\s+(?:if\s+not\s+exists\s+)?(?:public\.)?([a-z_0-9]+)""")

        /** Created by a member migration, but owned by `common::data-keys` (#537). */
        val NOT_MEMBER_OWNED = setOf("tenant_blind_index_key")

        val MEMBER_TABLE_TYPES =
            setOf(
                "Member",
                "MemberPerson",
                "MemberAddress",
                "MemberTransitionLog",
                "BylawPolicyVersion",
                "BylawParameter",
                "MemberIdentifier",
                "IdentityVerification",
                "MemberRelatedParty",
                "Employer",
                "MemberEmployment",
                "MemberSignatory",
                "MemberDocument",
                "MemberConsent",
                "DataSubjectRequest",
                "MemberRevision",
                "KycReview",
                "MemberTransitionReason",
                "MemberStatusRequest",
                "MemberExit",
                "MemberExitDroppedCancellation",
                "MemberAcknowledgement",
                "MemberImportBatch",
            )
    }
}
