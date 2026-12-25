package com.finaxis.platform.member.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Which documents are open to viewers, how many are held and which are uploaded (#543). */
class MemberDocumentTypeTests {
    @Test
    fun `only the photo and signature are open to viewers and held singly`() {
        val open = setOf(MemberDocumentType.PHOTO, MemberDocumentType.SIGNATURE)

        MemberDocumentType.entries.forEach { type ->
            assertEquals(type in open, type.openToViewers, type.name)
            assertEquals(if (type in open) 1 else 5, type.maximumCurrent, type.name)
        }
    }

    @Test
    fun `death records and signed forms are not added to an application`() {
        assertEquals(
            listOf(
                MemberDocumentType.DEATH_RECORD,
                MemberDocumentType.SIGNED_FORM,
                MemberDocumentType.GUARANTOR_FORM,
            ),
            MemberDocumentType.entries.filterNot { it.uploadedWithApplication },
        )
    }
}
