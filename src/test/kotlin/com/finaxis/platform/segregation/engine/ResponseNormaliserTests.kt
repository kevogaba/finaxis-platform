package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.web.api.ApiJsonCodec
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The normaliser's header rule (#514, decision L; Part 0 review item 7): a `Location`,
 * `Content-Disposition` or `Link` header is compared and read, with the probe value replaced in the
 * differential; a volatile header (`Date`, `X-Request-Id`) never reaches either oracle.
 */
class ResponseNormaliserTests {
    private val mapper = ApiJsonCodec().mapper
    private val probe = "0190a3c2-7d4e-7f10-9a3b-5c6d7e8f9012"

    @Test
    fun `a Location header is kept, with the probe value replaced`() {
        val headers = mapOf("location" to "/api/v1/branches/$probe")

        val normalised =
            ResponseNormaliser.normalise(
                Exchange(201, null, headers, ""),
                probe,
                mapper,
            )

        assertThat(normalised).contains("location: /api/v1/branches/<probe>")
        assertThat(ResponseNormaliser.visibleText(null, headers, "", mapper)).contains(probe)
    }

    @Test
    fun `the content headers are the only headers that reach the oracles`() {
        val headers = mapOf("date" to "Sat, 19 Dec 2026", "x-request-id" to "abc")

        val normalised =
            ResponseNormaliser.normalise(
                Exchange(200, null, headers, "ok"),
                probe,
                mapper,
            )

        assertThat(normalised).isEqualTo("200\n\nok")
        assertThat(ResponseNormaliser.visibleText(null, headers, "ok", mapper)).isEqualTo("\nok")
    }

    @Test
    fun `a Content-Disposition header names a download and is read by the foreign-data oracle`() {
        val headers = mapOf("content-disposition" to "attachment; filename=\"export.csv\"")

        val visible = ResponseNormaliser.visibleText(null, headers, "", mapper)

        assertThat(visible).contains("content-disposition: attachment; filename=\"export.csv\"")
    }
}
