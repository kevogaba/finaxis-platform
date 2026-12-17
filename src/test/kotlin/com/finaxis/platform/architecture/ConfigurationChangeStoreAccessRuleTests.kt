package com.finaxis.platform.architecture

import com.finaxis.platform.common.audit.ConfigurationChangeService
import com.finaxis.platform.common.audit.ConfigurationChangeStore
import com.finaxis.platform.common.audit.NewConfigurationChangeRow
import com.finaxis.platform.common.audit.adapter.outbound.persistence.JooqConfigurationChangeStore
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Only the recorder and its jOOQ store may touch the change store or the row it inserts (#504,
 * ADR 0060 D9): every other production class records through `ConfigurationChangeRecorder`, which
 * joins the caller's transaction, so a change row cannot be written around the write it describes.
 */
class ConfigurationChangeStoreAccessRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the recorder and its store reference the change store or its row`() {
        val portOwners =
            setOf(
                ConfigurationChangeStore::class.java,
                NewConfigurationChangeRow::class.java,
            )
        val allowed =
            setOf(
                ConfigurationChangeService::class.java,
                JooqConfigurationChangeStore::class.java,
            ) + portOwners

        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the recorder or its store") {
                    override fun test(input: JavaClass): Boolean =
                        allowed.none { input.isEquivalentTo(it) }
                },
            ).should()
            .dependOnClassesThat(
                object : DescribedPredicate<JavaClass>("are the change store or its row") {
                    override fun test(input: JavaClass): Boolean =
                        portOwners.any { input.isEquivalentTo(it) }
                },
            ).because(
                "a configuration change is recorded through ConfigurationChangeRecorder, in the " +
                    "caller's transaction; only the recorder and its store may insert the row",
            ).check(production)
    }

    /**
     * Only the store may name the generated jOOQ table or its record, or read the table through
     * the references holder (#504): another class that did could write the table around the
     * recorder.
     * The generated `jooq` package itself is excluded, since its own classes refer to the table.
     */
    @Test
    fun `only the store names the generated change table`() {
        val allowed = setOf(JooqConfigurationChangeStore::class.java)
        val notStoreOrGenerated =
            object : DescribedPredicate<JavaClass>("are not the store or generated jOOQ code") {
                override fun test(input: JavaClass): Boolean =
                    allowed.none { input.isEquivalentTo(it) } &&
                        !input.packageName.startsWith(JOOQ_PACKAGE)
            }

        noClasses()
            .that(notStoreOrGenerated)
            .should()
            .dependOnClassesThat(
                object : DescribedPredicate<JavaClass>("are the generated change table") {
                    override fun test(input: JavaClass): Boolean = input.name in TABLE_CLASSES
                },
            ).because("only JooqConfigurationChangeStore may name the change table (#504)")
            .check(production)

        noClasses()
            .that(notStoreOrGenerated)
            .should()
            .callMethodWhere(
                object : DescribedPredicate<JavaMethodCall>("read the change table getter") {
                    override fun test(input: JavaMethodCall): Boolean = isTableGetter(input)
                },
            ).because("only JooqConfigurationChangeStore may read the change table (#504)")
            .check(production)
    }

    /** Non-vacuity: the store really reads the table field, so the field rule above can fail. */
    @Test
    fun `the store reads the change table field, so the field rule is not vacuous`() {
        val store = production.get(JooqConfigurationChangeStore::class.java)
        assertTrue(store.methodCallsFromSelf.any { isTableGetter(it) })
    }

    /**
     * Whether [call] reads the change table through the generated `references` holder. The holder
     * is a Kotlin file, so the table is a private field read by its public getter.
     */
    private fun isTableGetter(call: JavaMethodCall): Boolean =
        call.target.owner.name == TABLES_HOLDER && call.target.name == TABLE_GETTER

    private companion object {
        const val JOOQ_PACKAGE = "com.finaxis.platform.jooq"
        const val TABLES_HOLDER = "com.finaxis.platform.jooq.tables.references.TablesKt"
        const val TABLE_GETTER = "getCONFIGURATION_CHANGE"
        val TABLE_CLASSES =
            setOf(
                "com.finaxis.platform.jooq.tables.ConfigurationChange",
                "com.finaxis.platform.jooq.tables.records.ConfigurationChangeRecord",
            )
    }
}
