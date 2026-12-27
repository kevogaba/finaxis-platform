package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.web.api.boundedPageOffset
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE_HISTORY
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.BusinessDateHistoryEntry
import com.finaxis.platform.lifecycle.application.BusinessDateHistoryPage
import com.finaxis.platform.lifecycle.application.BusinessDateHistoryRecord
import com.finaxis.platform.lifecycle.application.BusinessDateHistoryStore
import com.finaxis.platform.lifecycle.application.BusinessDateSnapshot
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.application.StoredSetting
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * jOOQ adapter for post-provisioning organisation settings updates. Settings are effective-dated:
 * updating a key closes its currently open row and inserts a new one.
 *
 * A sensitive value (#505, ADR 0060 decision A) is stored as a tenant-data envelope under the
 * tenant's data key, in the context [OrganisationSettingCiphertextSource.contextOf] names, and is
 * decrypted on every read. Reads and writes of a sensitive value run in the tenant's own
 * [com.finaxis.platform.common.datakeys.TenantDataScope] or request context, so a platform caller
 * opens the scope explicitly. This store is the only code that reads or writes a sensitive key's
 * `organisation_setting.setting_value` through the application. The other readers of that column
 * name their keys and read only non-sensitive ones: `JooqAuditRetentionStore` (the audit retention
 * key), `JooqAutoAdvanceCandidateStore` (the business-date auto-advance key) and the provisioning
 * store's reads (the default timezone and `settings.operational`). The provisioning store's
 * `saveSettings` writes no sensitive key: a draft refuses one (`StoredSetting.fromCatalog`).
 */
@Component("organisationSettingsStore")
class JooqOrganisationSettingsStore(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
    private val cipher: TenantDataCipher,
) : OrganisationSettingsStore {
    override fun currentSettings(
        organisationId: UUID,
        keys: Set<String>,
    ): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        return dsl
            .select(
                ORGANISATION_SETTING.SETTING_KEY,
                ORGANISATION_SETTING.SETTING_VALUE,
                ORGANISATION_SETTING.IS_SENSITIVE,
            ).from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.SETTING_KEY.`in`(keys))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .fetch()
            .associate { record -> settingEntry(organisationId, record) }
    }

    override fun updateSettings(
        organisationId: UUID,
        updates: Map<String, String>,
        actorId: UUID,
    ) {
        val now = now()
        updates.forEach { (key, value) ->
            // Serializes concurrent writers on the same (organisation, key) for the life of the
            // enclosing transaction: without this, two concurrent updates can each close the row
            // they read and insert their own replacement, leaving two rows with effective_to = null
            // (the schema only makes (organisation_id, setting_key, effective_from) unique).
            lockSettingKey(organisationId, key)
            closeCurrentSetting(organisationId, key, actorId, now)
            insertSetting(organisationId, key, value, actorId, now)
        }
    }

    override fun currentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? = findCurrentSetting(organisationId, key)

    private fun findCurrentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? =
        dsl
            .select(
                ORGANISATION_SETTING.SETTING_KEY,
                ORGANISATION_SETTING.SETTING_VALUE,
                ORGANISATION_SETTING.VALUE_TYPE,
                ORGANISATION_SETTING.IS_SENSITIVE,
            ).from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.SETTING_KEY.eq(key))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .fetchOne { record -> storedSetting(organisationId, record) }

    override fun lockedCurrentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? {
        // Outside a transaction the advisory lock would be released by the statement that took it.
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Reading a setting under its write lock requires an active transaction."
        }
        lockSettingKey(organisationId, key)
        return findCurrentSetting(organisationId, key)
    }

    override fun sharedSettingValue(
        organisationId: UUID,
        key: String,
    ): String? =
        dsl
            .select(settingText())
            .from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.SETTING_KEY.eq(key))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .forShare()
            .fetchOne()
            ?.value1()

    override fun currentSettingsList(organisationId: UUID): List<StoredSetting> =
        dsl
            .select(
                ORGANISATION_SETTING.SETTING_KEY,
                ORGANISATION_SETTING.SETTING_VALUE,
                ORGANISATION_SETTING.VALUE_TYPE,
                ORGANISATION_SETTING.IS_SENSITIVE,
            ).from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .fetch { record -> storedSetting(organisationId, record) }

    override fun upsertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        valueType: String,
        sensitive: Boolean,
        actorId: UUID,
    ): StoredSetting? {
        lockSettingKey(organisationId, key)
        val before = findCurrentSetting(organisationId, key)
        val now = now()
        closeCurrentSetting(organisationId, key, actorId, now)
        dsl
            .insertInto(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.ORGANISATION_ID, organisationId)
            .set(ORGANISATION_SETTING.SETTING_KEY, key)
            .set(
                ORGANISATION_SETTING.SETTING_VALUE,
                encodeValue(organisationId, key, value, sensitive),
            ).set(ORGANISATION_SETTING.VALUE_TYPE, valueType)
            .set(ORGANISATION_SETTING.IS_SENSITIVE, sensitive)
            .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now)
            .set(ORGANISATION_SETTING.CREATED_AT, now)
            .set(ORGANISATION_SETTING.CREATED_BY, actorId)
            .set(ORGANISATION_SETTING.UPDATED_AT, now)
            .set(ORGANISATION_SETTING.UPDATED_BY, actorId)
            .execute()
        return before
    }

    override fun deactivateSetting(
        organisationId: UUID,
        key: String,
        actorId: UUID,
    ): Boolean {
        lockSettingKey(organisationId, key)
        return closeCurrentSetting(organisationId, key, actorId, now()) == 1
    }

    private fun storedSetting(
        organisationId: UUID,
        record: org.jooq.Record,
    ): StoredSetting {
        val key = requireNotNull(record.get(ORGANISATION_SETTING.SETTING_KEY))
        val sensitive = record.get(ORGANISATION_SETTING.IS_SENSITIVE) ?: false
        return StoredSetting(
            key = key,
            value = decodeValue(organisationId, key, record, sensitive),
            valueType = requireNotNull(record.get(ORGANISATION_SETTING.VALUE_TYPE)),
            sensitive = sensitive,
        )
    }

    /**
     * The stored value of [key] in clear. A sensitive value is an envelope and is decrypted in the
     * tenant's scope; a value that is not an envelope fails closed in the codec.
     */
    private fun decodeValue(
        organisationId: UUID,
        key: String,
        record: org.jooq.Record,
        sensitive: Boolean,
    ): String {
        val stored =
            objectMapper.readValue(
                requireNotNull(record.get(ORGANISATION_SETTING.SETTING_VALUE)).data(),
                String::class.java,
            )
        return if (sensitive) {
            cipher.decryptText(
                organisationId,
                OrganisationSettingCiphertextSource.contextOf(key),
                stored,
            )
        } else {
            stored
        }
    }

    /** The JSON value to store for [value]: an envelope for a sensitive key, the text otherwise. */
    private fun encodeValue(
        organisationId: UUID,
        key: String,
        value: String,
        sensitive: Boolean,
    ): JSONB {
        val stored =
            if (sensitive) {
                cipher.encryptText(
                    organisationId,
                    OrganisationSettingCiphertextSource.contextOf(key),
                    value,
                )
            } else {
                value
            }
        return JSONB.jsonb(objectMapper.writeValueAsString(stored))
    }

    private fun lockSettingKey(
        organisationId: UUID,
        key: String,
    ) {
        dsl.execute(
            "select pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(?, 0))",
            "$organisationId:$key",
        )
    }

    private fun settingEntry(
        organisationId: UUID,
        record: org.jooq.Record,
    ): Pair<String, String> {
        val sensitive = record.get(ORGANISATION_SETTING.IS_SENSITIVE) ?: false
        val key = requireNotNull(record.get(ORGANISATION_SETTING.SETTING_KEY))
        return key to decodeValue(organisationId, key, record, sensitive)
    }

    private fun closeCurrentSetting(
        organisationId: UUID,
        key: String,
        actorId: UUID,
        now: java.time.OffsetDateTime,
    ): Int =
        dsl
            .update(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.EFFECTIVE_TO, now)
            .set(ORGANISATION_SETTING.UPDATED_AT, now)
            .set(ORGANISATION_SETTING.UPDATED_BY, actorId)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.SETTING_KEY.eq(key))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .execute()

    private fun insertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        actorId: UUID,
        now: java.time.OffsetDateTime,
    ) {
        dsl
            .insertInto(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.ORGANISATION_ID, organisationId)
            .set(ORGANISATION_SETTING.SETTING_KEY, key)
            .set(
                ORGANISATION_SETTING.SETTING_VALUE,
                JSONB.jsonb(objectMapper.writeValueAsString(value)),
            ).set(ORGANISATION_SETTING.VALUE_TYPE, "STRING")
            .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now)
            .set(ORGANISATION_SETTING.CREATED_AT, now)
            .set(ORGANISATION_SETTING.CREATED_BY, actorId)
            .set(ORGANISATION_SETTING.UPDATED_AT, now)
            .set(ORGANISATION_SETTING.UPDATED_BY, actorId)
            .execute()
    }

    private fun now() = clock.instant().atOffset(ZoneOffset.UTC)
}

/** jOOQ adapter for advancing the controlled, optimistically-locked organisation business date. */
@Component("businessDateStore")
class JooqBusinessDateStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : BusinessDateStore {
    override fun current(organisationId: UUID): BusinessDateSnapshot? =
        dsl
            .select(
                BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                BUSINESS_DATE.STATUS,
                BUSINESS_DATE.ROW_VERSION,
            ).from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .fetchOne(::businessDateSnapshot)

    /**
     * The same select with `FOR SHARE`, so the status comes back attached to a row this transaction
     * holds rather than to a snapshot a concurrent close-of-business may already have superseded.
     *
     * Above `READ COMMITTED` - and the posting path that calls this runs at `SERIALIZABLE` - a
     * `startCob` committed after this transaction's snapshot makes the statement raise `40001`
     * rather than return the stale `OPEN`. That failure is the point: it is what the caller's plain
     * read could not do. The active-transaction assertion comes first, as it does on every locking
     * statement in this package, because outside a transaction the lock would be taken and released
     * by the same statement and guarantee nothing at all.
     */
    override fun lockCurrentForPosting(organisationId: UUID): BusinessDateSnapshot? {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Locking an organisation's business date requires an active transaction."
        }
        return dsl
            .select(
                BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                BUSINESS_DATE.STATUS,
                BUSINESS_DATE.ROW_VERSION,
            ).from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .forShare()
            .fetchOne(::businessDateSnapshot)
    }

    override fun lockForChange(organisationId: UUID): BusinessDateSnapshot? {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Locking an organisation's business date requires an active transaction."
        }
        return dsl
            .select(
                BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                BUSINESS_DATE.STATUS,
                BUSINESS_DATE.ROW_VERSION,
            ).from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .forNoKeyUpdate()
            .fetchOne(::businessDateSnapshot)
    }

    override fun advance(
        organisationId: UUID,
        newDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean {
        val updated =
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, newDate)
                .set(BUSINESS_DATE.LAST_ADVANCED_AT, clock.instant().atOffset(ZoneOffset.UTC))
                .set(BUSINESS_DATE.ADVANCED_BY, actorId)
                .set(BUSINESS_DATE.ROW_VERSION, expectedRowVersion + 1)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .and(BUSINESS_DATE.ROW_VERSION.eq(expectedRowVersion))
                .execute()
        return updated == 1
    }

    override fun initialize(
        organisationId: UUID,
        initialDate: LocalDate,
        actorId: UUID,
    ): Boolean {
        val exists =
            dsl.fetchExists(
                dsl
                    .selectOne()
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId)),
            )
        if (exists) return false
        dsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, initialDate)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .set(BUSINESS_DATE.LAST_ADVANCED_AT, clock.instant().atOffset(ZoneOffset.UTC))
            .set(BUSINESS_DATE.ADVANCED_BY, actorId)
            .execute()
        return true
    }

    override fun changeStatus(
        organisationId: UUID,
        newStatus: String,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.STATUS, newStatus)
            .set(BUSINESS_DATE.ROW_VERSION, expectedRowVersion + 1)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_DATE.ROW_VERSION.eq(expectedRowVersion))
            .execute() == 1

    override fun startCob(
        organisationId: UUID,
        cobDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.STATUS, "CLOSING")
            .set(BUSINESS_DATE.CURRENT_COB_DATE, cobDate)
            .set(BUSINESS_DATE.ROW_VERSION, expectedRowVersion + 1)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_DATE.ROW_VERSION.eq(expectedRowVersion))
            .execute() == 1

    private companion object {
        fun businessDateSnapshot(record: org.jooq.Record): BusinessDateSnapshot =
            BusinessDateSnapshot(
                currentBusinessDate =
                    requireNotNull(record.get(BUSINESS_DATE.CURRENT_BUSINESS_DATE)),
                status = requireNotNull(record.get(BUSINESS_DATE.STATUS)),
                rowVersion = requireNotNull(record.get(BUSINESS_DATE.ROW_VERSION)),
            )
    }
}

/** jOOQ adapter for the append-only business-date / COB status change history. */
@Component("businessDateHistoryStore")
class JooqBusinessDateHistoryStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : BusinessDateHistoryStore {
    override fun append(entry: BusinessDateHistoryEntry) {
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        dsl
            .insertInto(BUSINESS_DATE_HISTORY)
            .set(BUSINESS_DATE_HISTORY.ORGANISATION_ID, entry.organisationId)
            .set(BUSINESS_DATE_HISTORY.EVENT_TYPE, entry.eventType)
            .set(BUSINESS_DATE_HISTORY.FROM_STATUS, entry.fromStatus)
            .set(BUSINESS_DATE_HISTORY.TO_STATUS, entry.toStatus)
            .set(BUSINESS_DATE_HISTORY.FROM_BUSINESS_DATE, entry.fromBusinessDate)
            .set(BUSINESS_DATE_HISTORY.TO_BUSINESS_DATE, entry.toBusinessDate)
            .set(BUSINESS_DATE_HISTORY.ACTOR_ID, entry.actorId)
            .set(BUSINESS_DATE_HISTORY.REASON, entry.reason)
            .set(BUSINESS_DATE_HISTORY.BUSINESS_DATE_OVERRIDE_ID, entry.overrideId)
            .set(BUSINESS_DATE_HISTORY.OCCURRED_AT, entry.occurredAt.atOffset(ZoneOffset.UTC))
            .set(BUSINESS_DATE_HISTORY.CREATED_AT, now)
            .set(BUSINESS_DATE_HISTORY.CREATED_BY, entry.actorId)
            .execute()
    }

    override fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): BusinessDateHistoryPage {
        val total =
            dsl
                .selectCount()
                .from(BUSINESS_DATE_HISTORY)
                .where(BUSINESS_DATE_HISTORY.ORGANISATION_ID.eq(organisationId))
                .fetchOne(0, Long::class.java) ?: 0L
        val offset =
            boundedPageOffset(page, size, total)
                ?: return BusinessDateHistoryPage(emptyList(), total)
        val items =
            dsl
                .select(
                    BUSINESS_DATE_HISTORY.EVENT_TYPE,
                    BUSINESS_DATE_HISTORY.FROM_STATUS,
                    BUSINESS_DATE_HISTORY.TO_STATUS,
                    BUSINESS_DATE_HISTORY.FROM_BUSINESS_DATE,
                    BUSINESS_DATE_HISTORY.TO_BUSINESS_DATE,
                    BUSINESS_DATE_HISTORY.ACTOR_ID,
                    BUSINESS_DATE_HISTORY.REASON,
                    BUSINESS_DATE_HISTORY.OCCURRED_AT,
                    BUSINESS_DATE_HISTORY.BUSINESS_DATE_OVERRIDE_ID,
                ).from(BUSINESS_DATE_HISTORY)
                .where(BUSINESS_DATE_HISTORY.ORGANISATION_ID.eq(organisationId))
                .orderBy(BUSINESS_DATE_HISTORY.OCCURRED_AT.desc())
                .limit(size)
                .offset(offset)
                .fetch(::historyRecord)
        return BusinessDateHistoryPage(items, total)
    }

    private fun historyRecord(record: org.jooq.Record): BusinessDateHistoryRecord =
        BusinessDateHistoryRecord(
            eventType = requireNotNull(record.get(BUSINESS_DATE_HISTORY.EVENT_TYPE)),
            fromStatus = record.get(BUSINESS_DATE_HISTORY.FROM_STATUS),
            toStatus = requireNotNull(record.get(BUSINESS_DATE_HISTORY.TO_STATUS)),
            fromBusinessDate = record.get(BUSINESS_DATE_HISTORY.FROM_BUSINESS_DATE),
            toBusinessDate = requireNotNull(record.get(BUSINESS_DATE_HISTORY.TO_BUSINESS_DATE)),
            actorId = record.get(BUSINESS_DATE_HISTORY.ACTOR_ID),
            reason = record.get(BUSINESS_DATE_HISTORY.REASON),
            occurredAt = requireNotNull(record.get(BUSINESS_DATE_HISTORY.OCCURRED_AT)).toInstant(),
            overrideId = record.get(BUSINESS_DATE_HISTORY.BUSINESS_DATE_OVERRIDE_ID),
        )
}
