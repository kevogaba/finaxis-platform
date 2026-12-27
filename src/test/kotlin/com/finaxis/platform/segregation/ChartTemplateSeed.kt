package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.support.ChartTemplateFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE
import org.jooq.DSLContext
import java.util.UUID

/** Plants the chart-template rows of the suite (#523); [dsl] is the owner's. */
class ChartTemplateSeed(
    private val dsl: DSLContext,
) {
    /** The global template and one tenant's pending adoption of it. */
    data class Planted(
        val templateId: UUID,
        val adoptionId: UUID,
    ) {
        /** The tenant resource the adoption routes are probed with. */
        fun ids(): Map<ResourceKind, UUID> =
            mapOf(ResourceKind.CHART_TEMPLATE_ADOPTION to adoptionId)

        /** The global template id, the same value for both tenants. */
        fun values(): Map<String, String> = mapOf("chart_template_id" to templateId.toString())
    }

    /**
     * One template of two accounts on [packId], shared by the tenants, and a `PENDING_APPROVAL`
     * adoption of [organisation], written directly because a seeded chart is not empty.
     */
    fun plant(
        packId: UUID,
        organisation: UUID,
        admin: UUID,
    ): Planted {
        val templateId = template(packId)
        val id = uuidV7()
        dsl.execute(
            "INSERT INTO public.chart_template_adoption (id, organisation_id, " +
                "chart_template_id, language_code, status, submitted_by, submitted_at, " +
                "created_at, created_by, updated_at, updated_by) VALUES " +
                "(?, ?, ?, 'en', 'PENDING_APPROVAL', ?, now(), now(), ?, now(), ?)",
            id,
            organisation,
            templateId,
            admin,
            admin,
            admin,
        )
        return Planted(templateId, id)
    }

    private fun template(packId: UUID): UUID =
        dsl
            .select(CHART_TEMPLATE.ID)
            .from(CHART_TEMPLATE)
            .where(CHART_TEMPLATE.PACK_ID.eq(packId))
            .and(CHART_TEMPLATE.STATUS.eq("ACTIVE"))
            // The seeded one: a class that ran before on this database may have left others.
            .orderBy(CHART_TEMPLATE.CREATED_AT)
            .limit(1)
            .fetchOne(CHART_TEMPLATE.ID)
            ?: ChartTemplateFixture(dsl).template(
                packId,
                listOf(
                    ChartTemplateFixture.AccountRow("1000", usage = "HEADER"),
                    ChartTemplateFixture.AccountRow("1010", parent = "1000"),
                ),
            )
}
