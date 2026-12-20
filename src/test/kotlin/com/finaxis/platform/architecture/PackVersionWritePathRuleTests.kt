package com.finaxis.platform.architecture

import com.finaxis.platform.jooq.tables.RegulatoryPackVersion
import com.finaxis.platform.jooq.tables.RegulatoryParameter
import com.finaxis.platform.jooq.tables.records.RegulatoryPackVersionRecord
import com.finaxis.platform.jooq.tables.records.RegulatoryParameterRecord
import com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryPackVersionStore
import com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryParameterStore
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.PackVersionTransitions
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Who may write a pack version's lifecycle or its parameters, and who may name the tables they
 * live in (#509, decision L). Only the pack-version services and transitions call the writers
 * (`updateLifecycle`, `approve`, `insert`, `insertAll`), on the port or on either adapter, and only
 * the persistence adapters of the regulatory module name the generated `regulatory_pack_version`
 * and `regulatory_parameter` tables, so a write cannot go around the lock order and the transition
 * log the services keep. The read paths and the stores themselves are not restricted; the generated
 * `jooq` package is excluded, since its own classes refer to the tables. The version store's reads
 * sit on `RegulatoryPackVersionInForceReads`, which the store extends (#510), so that interface is
 * listed with the store: a write moved onto it would still be seen.
 */
class PackVersionWritePathRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the pack-version services and transitions write a version or its parameters`() {
        val allowed =
            setOf(
                PackVersionTransitions::class.java,
                PackVersionProposalService::class.java,
                PackVersionDecisionService::class.java,
            )

        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the pack-version writers") {
                    override fun test(input: JavaClass): Boolean =
                        allowed.none { input.isEquivalentTo(it) }
                },
            ).should()
            .callMethodWhere(
                object : DescribedPredicate<JavaMethodCall>("write a pack version or parameter") {
                    override fun test(input: JavaMethodCall): Boolean = isWriter(input)
                },
            ).because(
                "a pack version's lifecycle and its parameters are written only by " +
                    "PackVersionTransitions and the two services, which keep the lock order and " +
                    "the transition log (#509, decision L)",
            ).check(production)
    }

    /** Only the persistence adapters may name the generated tables, their records or getters. */
    @Test
    fun `only the regulatory persistence adapters name the pack-version or parameter table`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not regulatory persistence code") {
                    override fun test(input: JavaClass): Boolean =
                        !input.packageName.startsWith(PERSISTENCE_PACKAGE) &&
                            !input.packageName.startsWith(JOOQ_PACKAGE)
                },
            ).should()
            .dependOnClassesThat(
                object : DescribedPredicate<JavaClass>("are the generated pack-version tables") {
                    override fun test(input: JavaClass): Boolean = input.name in TABLE_CLASSES
                },
            ).because("the pack-version tables are written only by their persistence adapters")
            .check(production)

        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not regulatory persistence code") {
                    override fun test(input: JavaClass): Boolean =
                        !input.packageName.startsWith(PERSISTENCE_PACKAGE) &&
                            !input.packageName.startsWith(JOOQ_PACKAGE)
                },
            ).should()
            .callMethodWhere(
                object : DescribedPredicate<JavaMethodCall>("read a pack-version table getter") {
                    override fun test(input: JavaMethodCall): Boolean = isTableGetter(input)
                },
            ).because("the pack-version tables are read and written only by their adapters")
            .check(production)
    }

    /** Non-vacuity: each writer really makes the calls the rule forbids, so it can fail. */
    @Test
    fun `the pack-version services and transitions make the writer calls the rule forbids`() {
        val transitions = production.get(PackVersionTransitions::class.java)
        assertTrue(
            transitions.methodCallsFromSelf.any { call ->
                isWriter(call) && call.target.name == UPDATE_LIFECYCLE
            },
            "PackVersionTransitions calls updateLifecycle",
        )

        val proposals = production.get(PackVersionProposalService::class.java)
        assertTrue(
            proposals.methodCallsFromSelf.any { call ->
                isWriter(call) && call.target.name == INSERT
            },
            "PackVersionProposalService calls insert",
        )
        assertTrue(
            proposals.methodCallsFromSelf.any { call ->
                isWriter(call) && call.target.name == INSERT_ALL
            },
            "PackVersionProposalService calls insertAll",
        )
    }

    /** Non-vacuity for the table rule: each adapter really reads its table through the getter. */
    @Test
    fun `each persistence adapter reads its table through the getter, not vacuously`() {
        val adapters =
            listOf(
                JooqRegulatoryPackVersionStore::class.java,
                JooqRegulatoryParameterStore::class.java,
            )
        for (adapter in adapters) {
            assertTrue(
                production.get(adapter).methodCallsFromSelf.any { isTableGetter(it) },
                "${adapter.simpleName} reads its table",
            )
        }
    }

    /**
     * Whether [call] is one of the writers: `updateLifecycle` or `insert` on the version store, or
     * `insertAll` on the parameter store, whether the owner is the port or the adapter it is called
     * through.
     */
    private fun isWriter(call: JavaMethodCall): Boolean {
        val owner = call.target.owner.name
        val name = call.target.name
        return (
            owner in VERSION_STORES &&
                (name == UPDATE_LIFECYCLE || name == INSERT || name == APPROVE)
        ) ||
            (owner in PARAMETER_STORES && name == INSERT_ALL)
    }

    /**
     * Whether [call] reads a pack-version table through the generated `references` holder, the
     * tables being private fields read by their public getters.
     */
    private fun isTableGetter(call: JavaMethodCall): Boolean =
        call.target.owner.name == TABLES_HOLDER && call.target.name in TABLE_GETTERS

    private companion object {
        const val JOOQ_PACKAGE = "com.finaxis.platform.jooq"
        const val PERSISTENCE_PACKAGE =
            "com.finaxis.platform.regulatory.adapter.outbound.persistence"
        const val TABLES_HOLDER = "com.finaxis.platform.jooq.tables.references.TablesKt"
        const val UPDATE_LIFECYCLE = "updateLifecycle"
        const val INSERT = "insert"
        const val APPROVE = "approve"
        const val INSERT_ALL = "insertAll"
        val VERSION_STORES: Set<String> =
            setOf(
                RegulatoryPackVersionStore::class.java.name,
                RegulatoryPackVersionInForceReads::class.java.name,
                JooqRegulatoryPackVersionStore::class.java.name,
            )
        val PARAMETER_STORES: Set<String> =
            setOf(
                RegulatoryParameterStore::class.java.name,
                JooqRegulatoryParameterStore::class.java.name,
            )
        val TABLE_GETTERS: Set<String> =
            setOf("getREGULATORY_PACK_VERSION", "getREGULATORY_PARAMETER")
        val TABLE_CLASSES: Set<String> =
            setOf(
                RegulatoryPackVersion::class.java.name,
                RegulatoryParameter::class.java.name,
                RegulatoryPackVersionRecord::class.java.name,
                RegulatoryParameterRecord::class.java.name,
            )
    }
}
