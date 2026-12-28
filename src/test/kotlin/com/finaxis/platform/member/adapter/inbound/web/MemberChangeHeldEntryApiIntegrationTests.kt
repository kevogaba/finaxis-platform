package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof that a proposed change names what the member already holds by its id: an entry
 * kept as it is, or a related party changed without typing again what the proposer sees masked.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberChangeHeldEntryApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `an entry kept by its id stays masked for the proposer, who never stated it`() {
            val admitted = admittedMember()
            val held = get(admitted.maker, "${path(admitted)}/related-parties").expect(200)
            val kin = held.required("related_parties").single().text("id")
            val elsewhere =
                admittedMember().let { get(it.maker, "${path(it)}/related-parties").expect(200) }
            val stranger = elsewhere.required("related_parties").single().text("id")
            val added =
                mapOf(
                    "relation_kind" to "NEXT_OF_KIN",
                    "full_name" to "Baraka Kin",
                    "relationship" to "Brother",
                    "contact" to "0712999888",
                )

            fun keeping(vararg ids: Any) =
                propose(
                    admitted,
                    "related_parties" to listOf(added),
                    "kept_related_party_ids" to ids.toList(),
                )

            listOf(
                keeping(kin, uuidV7()) to "kept_related_party_ids[1]",
                keeping(kin, stranger) to "kept_related_party_ids[1]",
                keeping(kin, kin) to "kept_related_party_ids[1]",
            ).forEach { (result, field) ->
                val refused = result.expect(422)
                assertEquals("member.kept_entry_unknown", refused.text("code"))
                assertEquals(
                    field,
                    refused.required("violations").single().text("field"),
                )
            }

            val change = keeping(kin).expect(201).text("id")
            val shown =
                detail(admitted, change)
                    .expect(200)
                    .required("values")
                    .required("related_parties")
                    .required("new")
                    .toList()
            assertEquals(listOf("Baraka Kin", "Neema Kin"), shown.map { it.text("full_name") })
            assertEquals(listOf(true, false), shown.map { it.required("changed").asBoolean() })
            assertEquals("+255712999888", shown[0].text("contact"))
            assertTrue(shown[1].text("contact").startsWith("*"))
        }

        @Test
        fun `a related party is changed by id, and what stays hidden is neither typed nor shown`() {
            val admitted = admittedMember()
            val held = get(admitted.maker, "${path(admitted)}/related-parties").expect(200)
            val kin = held.required("related_parties").single()
            val id = kin.text("id")

            fun amending(
                contact: String?,
                vararg ids: Any,
            ) = propose(
                admitted,
                "amended_related_parties" to
                    ids.map {
                        mapOf(
                            "related_party_id" to it,
                            "party" to
                                mapOf(
                                    "relation_kind" to "NEXT_OF_KIN",
                                    "full_name" to "Neema Kin Married",
                                    "relationship" to kin.text("relationship"),
                                    "contact" to contact,
                                ),
                        )
                    },
            )

            listOf(
                amending(null, uuidV7()) to "amended_related_parties[0]",
                amending(null, id, id) to "amended_related_parties[1]",
            ).forEach { (result, field) ->
                val refused = result.expect(422)
                assertEquals("member.kept_entry_unknown", refused.text("code"))
                assertEquals(field, refused.required("violations").single().text("field"))
            }

            fun shown(change: String) =
                detail(admitted, change)
                    .expect(200)
                    .required("values")
                    .required("related_parties")
                    .required("new")
                    .single()

            val first = amending(null, id).expect(201).text("id")
            assertEquals("Neema Kin Married", shown(first).text("full_name"))
            assertEquals(kin.text("contact"), shown(first).text("contact"))
            act(admitted.maker, admitted, first, "withdraw", 0).expect(200)

            val second = amending("0712999888", id).expect(201).text("id")
            assertEquals("+255712999888", shown(second).text("contact"))
        }
    }
