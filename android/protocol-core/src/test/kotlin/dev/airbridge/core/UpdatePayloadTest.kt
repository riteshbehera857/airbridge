package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Payload rules for `update_offer`, `update_request` and `update_status` (PROTOCOL §6.35–6.37). */
class UpdatePayloadTest {
    private val sha = "a".repeat(64)
    private val transferId = "9c1f3e7a-2b4d-4c6e-8a1b-3d5f7a9c1e2b"

    private fun envelope(type: String, payload: String): String =
        """{"v":1,"id":"00000000-0000-4000-8000-000000000035","ts":1,"type":"$type","payload":$payload}"""

    private fun offer(
        versionCode: String = "7",
        versionName: String = "\"0.1.0\"",
        size: String = "10",
        hash: String = "\"$sha\"",
        requested: String = "false",
        extra: String = ""
    ): String = envelope(
        "update_offer",
        """{"versionCode":$versionCode,"versionName":$versionName,"size":$size,""" +
            """"sha256":$hash,"requested":$requested$extra}"""
    )

    private fun rejects(json: String) {
        assertThrows(Exception::class.java, { ControlEnvelope.decode(json) }, json)
    }

    @Test
    fun offerDecodes() {
        assertEquals(
            UpdateOfferPayload(
                versionCode = 7,
                versionName = "0.1.0",
                size = 10,
                sha256 = sha,
                requested = false
            ),
            ControlEnvelope.decode(offer()).payload
        )
    }

    @Test
    fun offerRejectsBadFields() {
        rejects(offer(versionCode = "0"))
        rejects(offer(versionCode = "2100000001"))
        rejects(offer(versionCode = "\"7\""))
        rejects(offer(versionName = "\"\""))
        rejects(offer(versionName = "\"${"v".repeat(65)}\""))
        rejects(offer(size = "0"))
        rejects(offer(size = "1073741825"))
        rejects(offer(hash = "\"${"a".repeat(63)}\""))
        rejects(offer(requested = "\"false\""))
        rejects(offer(extra = ""","url":"https://example.com""""))
        rejects(envelope("update_offer", """{"versionCode":7,"versionName":"0.1.0","size":10,"sha256":"$sha"}"""))
    }

    @Test
    fun requestDecodesAndRejectsBadFields() {
        val good = envelope("update_request", """{"transferId":"$transferId","sha256":"$sha"}""")
        assertEquals(UpdateRequestPayload(transferId, sha), ControlEnvelope.decode(good).payload)

        rejects(envelope("update_request", """{"transferId":"${transferId.uppercase()}","sha256":"$sha"}"""))
        rejects(envelope("update_request", """{"transferId":"$transferId","sha256":"abc"}"""))
        rejects(envelope("update_request", """{"transferId":"$transferId"}"""))
        rejects(envelope("update_request", """{"transferId":"$transferId","sha256":"$sha","path":"/x"}"""))
    }

    @Test
    fun statusOmitsAnAbsentError() {
        val payload = UpdateStatusPayload(versionCode = 7, versionName = "0.1.0", state = UpdateState.CURRENT)
        val json = ControlEnvelope.create(payload).canonicalJsonString()
        assertFalse(json.contains("error"), json)
        assertEquals(payload, ControlEnvelope.decode(json).payload)
    }

    @Test
    fun statusKeepsAnUnknownErrorCode() {
        val json = envelope(
            "update_status",
            """{"versionCode":7,"versionName":"0.1.0","state":"failed","error":"a_code_added_later"}"""
        )
        assertEquals(
            "a_code_added_later",
            (ControlEnvelope.decode(json).payload as UpdateStatusPayload).error
        )
    }

    @Test
    fun statusRejectsBadFields() {
        val start = """{"versionCode":7,"versionName":"0.1.0","""
        rejects(envelope("update_status", """$start"state":"rebooting"}"""))
        rejects(envelope("update_status", """$start"state":"failed","error":null}"""))
        rejects(envelope("update_status", """$start"state":"failed","error":""}"""))
        rejects(envelope("update_status", """{"versionCode":"7","versionName":"0.1.0","state":"current"}"""))
        rejects(envelope("update_status", """$start"state":"current","extra":1}"""))
    }
}
