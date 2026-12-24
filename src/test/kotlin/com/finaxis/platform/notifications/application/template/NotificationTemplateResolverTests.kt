package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.notifications.NotificationBusinessDateLookup
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The language and override order of template resolution (ADR 0062 W7). */
class NotificationTemplateResolverTests {
    private val organisation = uuidV7()
    private val today = LocalDate.of(2027, 1, 4)
    private val store = mock(NotificationTemplateStore::class.java)
    private val policy = mock(RegulatoryPolicy::class.java)
    private val snapshot = mock(PolicySnapshot::class.java)
    private val resolver =
        NotificationTemplateResolver(store, policy, NotificationBusinessDateLookup { today })

    @Test
    fun `the preferred language comes first, then the tenant default, then English`() {
        val english = template("en")
        val swahili = template("sw")
        val french = template("fr")
        givenDefault("sw")

        given(english, swahili, french)
        assertEquals(french, resolve("fr"))
        given(english, swahili)
        assertEquals(swahili, resolve("fr"))
        given(english)
        assertEquals(english, resolve("fr"))
        given()
        assertNull(resolve("fr"))
    }

    @Test
    fun `a tenant's own text wins within a language, not across languages`() {
        val platformSwahili = template("sw")
        val ownSwahili = template("sw", organisation)
        val ownEnglish = template("en", organisation)
        givenDefault("en")

        given(platformSwahili, ownSwahili, ownEnglish)
        assertEquals(ownSwahili, resolve("sw"))
        given(platformSwahili, ownEnglish)
        assertEquals(platformSwahili, resolve("sw"))
    }

    @Test
    fun `a tenant with no pack binding has English as its default`() {
        val english = template("en")
        `when`(policy.forTenant(organisation, today))
            .thenThrow(RegulatoryPolicyErrors.bindingMissing)

        given(english, template("sw"))

        assertEquals(english, resolve("fr"))
        assertEquals(english, resolve(null))
    }

    private fun resolve(language: String?) =
        resolver.resolve(
            organisation,
            NotificationEvent.MEMBER_ADMITTED,
            NotificationChannel.SMS,
            language,
        )

    private fun given(vararg templates: NotificationTemplate) {
        `when`(
            store.active(
                organisation,
                NotificationEvent.MEMBER_ADMITTED.code,
                NotificationChannel.SMS,
            ),
        ).thenReturn(templates.toList())
    }

    private fun givenDefault(language: String) {
        `when`(snapshot.defaultLanguage()).thenReturn(language)
        `when`(policy.forTenant(organisation, today)).thenReturn(snapshot)
    }

    private fun template(
        language: String,
        owner: UUID? = null,
    ) = NotificationTemplate(
        id = uuidV7(),
        organisationId = owner,
        eventCode = NotificationEvent.MEMBER_ADMITTED.code,
        channel = NotificationChannel.SMS,
        language = language,
        subject = null,
        body = "text",
        active = true,
        rowVersion = 0,
        updatedAt = Instant.EPOCH,
    )
}
