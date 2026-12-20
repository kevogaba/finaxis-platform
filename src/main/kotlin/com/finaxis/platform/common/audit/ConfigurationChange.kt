package com.finaxis.platform.common.audit

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * What a configuration change did to one column (#504, ADR 0060 D9; ERD "Column definitions for
 * the #504 table"): the column was added, modified or deleted.
 */
enum class ConfigurationChangeKind {
    /** The entity or key is new: there is no prior side, only a new value. */
    ADD,

    /** The column held one value and now holds another. */
    MODIFY,

    /** The entity or key no longer exists: there is a prior side and no new side. */
    DELETE,
}

/**
 * The kind of actor behind a configuration write, mirroring `configuration_change.actor_type`.
 * A system write has no user (the ERD's 'Actor' bullet); a user write carries its id.
 */
enum class ConfigurationChangeActorType {
    /** A person, identified by `actor_user_id`. */
    USER,

    /** A platform write with no person behind it. */
    SYSTEM,

    /** A service account. */
    SERVICE_ACCOUNT,

    /** An external integration. */
    INTEGRATION,

    /** A database or data migration. */
    MIGRATION,

    /** A scheduled job. */
    SCHEDULER,
}

/**
 * The normalised encoding of a configuration value (ERD "Writing a change row", decision F).
 * Every value is reduced to a form that serialises to the same JSON whenever it is the same
 * value, so that a decimal's scale (`100` against `100.000000`) is never a change. A collection
 * becomes a `List` in its iteration order: a `Set` comes out in whatever order it iterates, so
 * callers pass an ordered collection. No value is converted by reference, only by content.
 */
object ConfigurationValues {
    /** The text a sensitive value is stored as on every present side. */
    const val MASK = "***REDACTED***"

    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

    /**
     * Returns [value] in its normalised form: `null` stays `null`, strings and booleans are kept,
     * integers become `Long`, a decimal becomes its plain text without trailing zeros, a UUID its
     * text, a date `dd-MM-yyyy`, an enum its name, and collections and string-keyed maps are
     * normalised element by element (a map keeps its order). Any other type is refused with a
     * message that never shows the value.
     */
    fun normalise(value: Any?): Any? =
        when (value) {
            is Collection<*> -> value.map(::normalise)
            is Map<*, *> -> normaliseMap(value)
            else -> normaliseScalar(value)
        }

    private fun normaliseScalar(value: Any?): Any? =
        when (value) {
            null, is String, is Boolean -> {
                value
            }

            is Int, is Short, is Long -> {
                (value as Number).toLong()
            }

            is BigDecimal -> {
                value.stripTrailingZeros().toPlainString()
            }

            is UUID -> {
                value.toString()
            }

            is LocalDate -> {
                value.format(DATE_FORMAT)
            }

            is Enum<*> -> {
                value.name
            }

            else -> {
                throw IllegalArgumentException(
                    "Unsupported configuration value type: ${value::class.simpleName}",
                )
            }
        }

    private fun normaliseMap(value: Map<*, *>): Map<String, Any?> {
        val normalised = LinkedHashMap<String, Any?>()
        for ((key, entry) in value) {
            require(key is String) {
                "Unsupported configuration map key type: ${key?.let { it::class.simpleName }}"
            }
            normalised[key] = normalise(entry)
        }
        return normalised
    }
}

/**
 * One column's change inside a [ConfigurationChange] (ADR 0060 D9; ERD "Writing a change row").
 * Values are held normalised ([ConfigurationValues.normalise]). A [sensitive] column holds
 * [ConfigurationValues.MASK] on every side that is present, from the moment it is built: the raw
 * value never lives in this object, so a `toString` or a dump cannot expose it. Not a data class:
 * a `copy` would bypass the factories that decide the kind and the masking.
 */
class ColumnChange private constructor(
    /** The physical column name, or a catalogue key for a JSON-valued row. */
    val column: String,
    val kind: ConfigurationChangeKind,
    /** The before-side, or `null` when there is none (an `ADD`); the mask when sensitive. */
    val oldValue: Any?,
    /** The after-side, or `null` when there is none (a `DELETE`); the mask when sensitive. */
    val newValue: Any?,
    /** Whether the value is catalogue-sensitive; a present side then holds the mask. */
    val sensitive: Boolean,
) {
    /** The factories; each fixes the kind of change, and every value is normalised here. */
    companion object {
        /**
         * A column (or key) that had no value and now holds [value]: the entity or key is new,
         * so there is no prior side.
         */
        fun added(
            column: String,
            value: Any?,
            sensitive: Boolean = false,
        ): ColumnChange = of(column, ConfigurationChangeKind.ADD, null, value, sensitive)

        /** A column whose value changed from [oldValue] to [newValue]. */
        fun modified(
            column: String,
            oldValue: Any?,
            newValue: Any?,
            sensitive: Boolean = false,
        ): ColumnChange = of(column, ConfigurationChangeKind.MODIFY, oldValue, newValue, sensitive)

        /**
         * A column (or key) that held [oldValue] and no longer exists: there is a prior side and
         * no new side.
         */
        fun deleted(
            column: String,
            oldValue: Any?,
            sensitive: Boolean = false,
        ): ColumnChange = of(column, ConfigurationChangeKind.DELETE, oldValue, null, sensitive)

        /**
         * The change of one column, or `null` when the normalised values are equal, so an
         * unchanged column writes no row. The comparison is made on normalised values, so `100`
         * and `100.000000` are equal. A `null` [oldValue] with a non-null [newValue] is a `MODIFY`
         * whose old side is the JSON `null` (a present side that holds SQL `NULL`), not an `ADD`,
         * by the sides rule of `chk_configuration_change_sides`; use [added] for a new column.
         */
        fun diff(
            column: String,
            oldValue: Any?,
            newValue: Any?,
            sensitive: Boolean = false,
        ): ColumnChange? {
            if (ConfigurationValues.normalise(oldValue) ==
                ConfigurationValues.normalise(newValue)
            ) {
                return null
            }
            return of(column, ConfigurationChangeKind.MODIFY, oldValue, newValue, sensitive)
        }

        /** Builds the change, normalising and masking each present side exactly once. */
        private fun of(
            column: String,
            kind: ConfigurationChangeKind,
            oldValue: Any?,
            newValue: Any?,
            sensitive: Boolean,
        ): ColumnChange =
            ColumnChange(
                column = column,
                kind = kind,
                oldValue = side(kind != ConfigurationChangeKind.ADD, oldValue, sensitive),
                newValue = side(kind != ConfigurationChangeKind.DELETE, newValue, sensitive),
                sensitive = sensitive,
            )

        private fun side(
            present: Boolean,
            value: Any?,
            sensitive: Boolean,
        ): Any? =
            when {
                !present -> null
                sensitive -> ConfigurationValues.MASK
                else -> ConfigurationValues.normalise(value)
            }
    }
}

/**
 * The changes one configuration write made to one entity (ADR 0060 D9, W4; ERD "Writing a change
 * row"). One row is recorded per column in [columns]. [actorId] is the person behind the write, or
 * `null` (or the system-actor sentinel) for a system write. [approvedBy] is set on a row written by
 * an approval act and equals the approving actor (ERD "Writing a change row", decision E).
 * [branchId] is the branch the entity belongs to, when it has one.
 */
data class ConfigurationChange(
    val organisationId: UUID,
    val actorId: UUID?,
    val module: String,
    val entityType: String,
    val entityId: UUID,
    val tableAffected: String,
    val columns: List<ColumnChange>,
    val approvedBy: UUID? = null,
    val branchId: UUID? = null,
)

/**
 * Records configuration changes (ADR 0060 D9, W4; #504). Implementations join the caller's
 * transaction (`MANDATORY`): a change row commits or rolls back with the write it describes, so it
 * is never written after the commit and never outside a transaction. Nothing is written for a
 * change with no columns.
 */
interface ConfigurationChangeRecorder {
    /** Writes one row per column of [change], in the caller's transaction. */
    fun record(change: ConfigurationChange)
}

/**
 * One `configuration_change` row ready to insert (ERD "Column definitions for the #504 table").
 * [oldValueJson] and [newValueJson] are the serialised JSON of each present side; `null` means that
 * side is absent. [valueMasked] is true when a present side is the mask.
 */
data class NewConfigurationChangeRow(
    val organisationId: UUID,
    val actorType: ConfigurationChangeActorType,
    val actorUserId: UUID?,
    val approvedBy: UUID?,
    val branchId: UUID?,
    val module: String,
    val entityType: String,
    val entityId: UUID,
    val tableAffected: String,
    val columnAffected: String,
    val changeKind: ConfigurationChangeKind,
    val oldValueJson: String?,
    val newValueJson: String?,
    val valueMasked: Boolean,
    val requestId: String?,
)

/** Persistence port of the change log: inserts rows in the caller's transaction (#504). */
interface ConfigurationChangeStore {
    /** Inserts [rows] in one statement; nothing for an empty list. */
    fun insert(rows: List<NewConfigurationChangeRow>)
}

/**
 * A bounded, tenant-scoped search of the change log (#504, ADR 0060 D9). [organisationId] is
 * always applied; every other field is optional and combines with AND. [occurredFrom] is
 * inclusive and [occurredTo] exclusive. [page] is zero-based and [size] is the page size.
 */
data class ConfigurationChangeFilter(
    val organisationId: UUID,
    val occurredFrom: Instant? = null,
    val occurredTo: Instant? = null,
    val entityType: String? = null,
    val entityId: UUID? = null,
    val actorUserId: UUID? = null,
    val page: Int = 0,
    val size: Int = 25,
)

/**
 * One `configuration_change` row as a reader sees it (#504). [oldValueJson] and [newValueJson] are
 * the JSON text of each side (`null` when the change kind has no such side); a masked value is
 * already the mask on the stored row, so it is served masked, with [valueMasked] set.
 */
data class ConfigurationChangeEntry(
    val id: UUID,
    val occurredAt: Instant,
    val actorType: String,
    val actorUserId: UUID?,
    val approvedBy: UUID?,
    val branchId: UUID?,
    val module: String,
    val entityType: String,
    val entityId: UUID,
    val tableAffected: String,
    val columnAffected: String,
    val changeKind: ConfigurationChangeKind,
    val oldValueJson: String?,
    val newValueJson: String?,
    val valueMasked: Boolean,
    val requestId: String?,
)

/** One page of [ConfigurationChangeEntry], newest first, with the total of all matches. */
data class ConfigurationChangePage(
    val items: List<ConfigurationChangeEntry>,
    val totalItems: Long,
)

/**
 * Read port of the change log (#504). Kept apart from [ConfigurationChangeStore], which only the
 * recorder may reference (`ConfigurationChangeStoreAccessRuleTests`): a reader never inserts.
 */
interface ConfigurationChangeQueries {
    /** Returns the page of [filter]'s matches in the filter's organisation, newest first. */
    fun search(filter: ConfigurationChangeFilter): ConfigurationChangePage
}
