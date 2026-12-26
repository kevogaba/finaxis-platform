package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import org.jooq.DSLContext
import org.jooq.JSONB
import java.time.OffsetDateTime
import java.util.UUID

/** Stores the switch [key] off, as the approved request of ADR 0066 leaves it. */
fun DSLContext.switchSecondPersonOff(
    organisation: UUID,
    key: String,
) = storeSetting(organisation, key, "false", "BOOLEAN")

/** Stores the tenant setting [key], never set before, as [value]. */
fun DSLContext.storeSetting(
    organisation: UUID,
    key: String,
    value: String,
    type: String = "STRING",
) {
    val now = OffsetDateTime.now()
    insertInto(ORGANISATION_SETTING)
        .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
        .set(ORGANISATION_SETTING.SETTING_KEY, key)
        .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"$value\""))
        .set(ORGANISATION_SETTING.VALUE_TYPE, type)
        .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now)
        .set(ORGANISATION_SETTING.CREATED_AT, now)
        .set(ORGANISATION_SETTING.UPDATED_AT, now)
        .execute()
}

/** Severity and whether `selfApproved` is a fact, of the successful [action] rows. */
fun DSLContext.selfApprovals(
    organisation: UUID,
    action: String,
): List<Pair<String?, Boolean>> =
    selectFrom(AUDIT_EVENT)
        .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
        .and(AUDIT_EVENT.ACTION.eq(action))
        .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
        .orderBy(AUDIT_EVENT.EVENT_TIME)
        .fetch { it.severity to ("selfApproved" in it.metadataJsonb?.data().orEmpty()) }
