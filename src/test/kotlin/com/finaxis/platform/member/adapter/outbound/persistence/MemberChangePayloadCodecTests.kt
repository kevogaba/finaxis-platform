package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.application.change.IdentifierValues
import com.finaxis.platform.member.application.change.IdentityValues
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.SectionChange
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

/** A stored change must still be read by a later release: its field names are pinned. */
class MemberChangePayloadCodecTests {
    private val branch = uuidV7()

    private val payload =
        MemberChangePayload(
            homeBranch = SectionChange(branch, branch),
            identity =
                SectionChange(
                    IdentityValues(null, person("Asha")),
                    IdentityValues(null, person("Aisha")),
                ),
            language = SectionChange("en", "sw"),
            identifiers =
                SectionChange(
                    emptyList(),
                    listOf(
                        IdentifierValues(
                            IdentifierType.PASSPORT,
                            "AB123456",
                            LocalDate.of(2030, 1, 31),
                        ),
                    ),
                ),
            relatedParties =
                SectionChange(
                    emptyList(),
                    listOf(
                        RelatedParty(
                            kind = RelationKind.NOMINEE,
                            fullName = "Neema",
                            relationship = "Sister",
                            allocationPercent = BigDecimal("50.00"),
                        ),
                    ),
                ),
        )

    @Test
    fun `a payload reads back equal, with the share's scale`() {
        val read = MemberChangePayloadCodec.decode(MemberChangePayloadCodec.encode(payload))

        assertEquals(payload, read)
        assertEquals(
            "50.00",
            read.relatedParties!!
                .after
                .single()
                .allocationPercent!!
                .toPlainString(),
        )
    }

    @Test
    fun `the stored field names are version 1's`() {
        val file = uuidV7()
        val replaced = uuidV7()
        val stored =
            """
            {"version":1,"language":{"before":"en","after":"sw"},
             "identifiers":{"before":[],"after":[
              {"type":"PASSPORT","value":"AB123456","expiresOn":"2030-01-31"}]},
             "documentReplacements":[
              {"documentId":"$file","replaces":["$replaced"]}]}
            """.trimIndent()

        val read = MemberChangePayloadCodec.decode(stored)

        assertEquals("sw", read.language?.after)
        assertEquals(
            "AB123456",
            read.identifiers
                ?.after
                ?.single()
                ?.value,
        )
        assertEquals(setOf(replaced), read.replacedBy(listOf(file)))
    }

    private fun person(first: String) =
        MemberPerson(
            firstName = first,
            middleName = null,
            lastName = "Mollel",
            dateOfBirth = LocalDate.of(1990, 1, 31),
            placeOfBirth = null,
            occupation = null,
            gender = null,
            maritalStatus = null,
            nationality = null,
        )
}
