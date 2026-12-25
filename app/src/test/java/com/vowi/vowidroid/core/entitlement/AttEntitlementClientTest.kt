package com.vowi.vowidroid.core.entitlement

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.vowi.vowidroid.core.ike.EapAka
import com.vowi.vowidroid.core.ike.EapPacket
import com.vowi.vowidroid.core.sim.AkaChallenge
import com.vowi.vowidroid.core.sim.AkaResult
import com.vowi.vowidroid.core.util.concat
import com.vowi.vowidroid.core.util.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URLDecoder
import java.util.Base64
import java.util.zip.GZIPInputStream

/** The AT&T entitlement client against a scripted copy of their web service. */
class AttEntitlementClientTest {
    private val imsi = "310280123456789"
    private val identity = Ts43.eapIdentity(imsi, "310", "280")
    private val imei = "352099001761481"
    private val ik = ByteArray(16) { (it + 1).toByte() }
    private val ck = ByteArray(16) { (0x10 + it).toByte() }
    private val res = "0102030405060708".hexToBytes()
    private val rand = ByteArray(16) { (0x40 + it).toByte() }
    private val autn = ByteArray(16) { (0x60 + it).toByte() }
    private val kAut = EapAka.deriveKeys(identity.toByteArray(Charsets.US_ASCII), ik, ck).kAut
    private val portal = "https://attdashboard.wireless.att.com/softphone/primary"

    private fun sim(): (AkaChallenge) -> AkaResult = { AkaResult(res, ck, ik, null) }

    private fun challenge(identifier: Int): ByteArray {
        val data = concat(
            byteArrayOf(EapAka.SUBTYPE_CHALLENGE.toByte(), 0, 0),
            EapAka.marshalAttribute(EapAka.AT_RAND, concat(ByteArray(2), rand)),
            EapAka.marshalAttribute(EapAka.AT_AUTN, concat(ByteArray(2), autn)),
            EapAka.marshalAttribute(EapAka.AT_MAC, ByteArray(18)),
        )
        val packet = EapAka.marshalPacket(EapPacket(EapAka.CODE_REQUEST, identifier, EapAka.TYPE_AKA, data))
        System.arraycopy(EapAka.mac(kAut, packet), 0, packet, packet.size - 16, 16)
        return packet
    }

    /** The messages a call carries, after undoing the gzip the carrier insists on. */
    private fun sent(call: HttpCall): JsonArray {
        assertEquals("gzip", call.header("Content-Encoding"))
        val raw = GZIPInputStream(call.body!!.inputStream()).use { it.readBytes() }
        return JsonParser.parseString(String(raw, Charsets.UTF_8)).asJsonArray
    }

    private fun reply(vararg messages: String) =
        HttpReply(200, mapOf("Content-Type" to listOf("application/json")), messages.joinToString(",", "[", "]").toByteArray())

    /** Challenges the SIM once, then answers each operation in turn. */
    private class Service(val script: (JsonArray) -> HttpReply) : HttpTransport {
        val calls = ArrayList<HttpCall>()
        override fun exchange(call: HttpCall): HttpReply {
            calls += call
            return script(sentOf(call))
        }
        companion object {
            fun sentOf(call: HttpCall): JsonArray {
                val raw = GZIPInputStream(call.body!!.inputStream()).use { it.readBytes() }
                return JsonParser.parseString(String(raw, Charsets.UTF_8)).asJsonArray
            }
        }
    }

    private fun service(portalUrl: String = portal, vowifiEnabled: Boolean = true, locationOnFile: Boolean = false): Service =
        Service { messages ->
            val authentication = messages[0].asJsonObject
            val operation = messages.drop(1).firstOrNull()?.asJsonObject
            when {
                !authentication.has("aka-challenge-rsp") -> reply(
                    """{"message-id":1,"response-code":1003,"aka-challenge":"${Base64.getEncoder().encodeToString(challenge(7))}"}""",
                )
                operation == null -> reply("""{"message-id":1,"response-code":1000,"aka-token":"tok-att"}""")
                operation.get("method").asString == "getMSISDN" -> reply(
                    """{"message-id":1,"response-code":1000}""",
                    """{"message-id":2,"response-code":1000,"service-fingerprint":"fp-1"}""",
                )
                operation.get("method").asString == "serviceEntitlementStatus" -> reply(
                    """{"message-id":1,"response-code":1000}""",
                    """{"message-id":2,"response-code":1000,"service-entitlement":[{"service-name":"vowifi","entitlement-status":${if (vowifiEnabled) 1000 else 1001}}]}""",
                )
                operation.get("method").asString == "manageLocationAndTC" -> reply(
                    """{"message-id":1,"response-code":1000}""",
                    """{"message-id":2,"response-code":1000,"server-url":"$portalUrl","server-data":"tok+en/val=","location-status":$locationOnFile,"tc-status":false}""",
                )
                else -> fail("unexpected method ${operation.get("method").asString}").let { reply() }
            }
        }

    private fun client(service: Service) = AttEntitlementClient(service, identity, imei, sim())

    @Test
    fun `signs in with the SIM and returns the carrier's address page`() {
        val service = service()
        val answer = client(service).queryVowifi()

        assertEquals(portal, answer.serviceFlowUrl)
        // The page takes the carrier's one-time token as a form field, so it must survive encoding.
        assertEquals("tok+en/val=", URLDecoder.decode(answer.serviceFlowUserData.removePrefix("token="), "UTF-8"))
        assertEquals(Ts43.ENTITLEMENT_ENABLED, answer.entitlementStatus)
        assertEquals(Ts43.STATUS_NOT_AVAILABLE, answer.addrStatus)
        assertFalse(answer.addressOnFile)
        // What decides whether the app opens the page: a usable URL on a carrier that is not refusing the device.
        assertFalse(answer.incompatible)
        assertTrue(answer.serviceFlowUrl.isNotEmpty())
    }

    @Test
    fun `sends the device as an IMEI urn and gzips every request`() {
        val service = service()
        client(service).queryVowifi()

        val first = sent(service.calls.first())
        val authentication = first[0].asJsonObject
        assertEquals("3gppAuthentication", authentication.get("method").asString)
        assertEquals(identity, authentication.get("imsi-eap").asString)
        assertEquals(
            "urn:gsma:imei:35209900-176148-0",
            String(Base64.getDecoder().decode(authentication.get("device-id").asString), Charsets.US_ASCII),
        )
        service.calls.forEach { assertEquals("gzip", it.header("Content-Encoding")) }
    }

    @Test
    fun `carries the carrier's token once it is issued`() {
        val service = service()
        client(service).queryVowifi()

        val later = sent(service.calls.last())[0].asJsonObject
        assertEquals("tok-att", later.get("aka-token").asString)
    }

    @Test
    fun `reports Wi-Fi calling that the carrier has not enabled`() {
        val answer = client(service(vowifiEnabled = false)).queryVowifi()
        assertEquals(Ts43.ENTITLEMENT_DISABLED, answer.entitlementStatus)
    }

    @Test
    fun `reports an address the carrier already holds`() {
        val answer = client(service(locationOnFile = true)).queryVowifi()
        assertEquals(Ts43.STATUS_AVAILABLE, answer.addrStatus)
        assertTrue(answer.addressOnFile)
    }

    @Test
    fun `refuses an address page anywhere but the carrier's own host`() {
        for (url in listOf(
            "https://attdashboard.wireless.att.com.evil.test/softphone/primary",
            "http://attdashboard.wireless.att.com/softphone/primary",
            "https://user:pass@attdashboard.wireless.att.com/softphone/primary",
            "https://other.att.com/softphone/primary",
        )) {
            try {
                client(service(portalUrl = url)).queryVowifi()
                fail("accepted $url")
            } catch (error: EntitlementException) {
                assertTrue(error.message!!.contains("emergency address page"))
            }
        }
    }

    @Test
    fun `will not start without the line's IMEI`() {
        for (bad in listOf("", "12345", "35209900176148X", "3520990017614810")) {
            try {
                AttEntitlementClient(service(), identity, bad, sim()).queryVowifi()
                fail("accepted IMEI '$bad'")
            } catch (error: EntitlementException) {
                assertTrue(error.message!!.contains("IMEI"))
            }
        }
    }

    @Test
    fun `gives up rather than answering challenges forever`() {
        val always = Service { reply("""{"message-id":1,"response-code":1003,"aka-challenge":"${Base64.getEncoder().encodeToString(challenge(7))}"}""") }
        try {
            client(always).queryVowifi()
            fail("kept going")
        } catch (error: EntitlementException) {
            assertTrue(error.message!!.contains("kept challenging"))
        }
    }

    @Test
    fun `surfaces a refused operation`() {
        val refusing = Service { messages ->
            val authentication = messages[0].asJsonObject
            if (!authentication.has("aka-challenge-rsp")) {
                reply("""{"message-id":1,"response-code":1003,"aka-challenge":"${Base64.getEncoder().encodeToString(challenge(7))}"}""")
            } else {
                reply("""{"message-id":1,"response-code":1000}""", """{"message-id":2,"response-code":1004}""")
            }
        }
        try {
            client(refusing).queryVowifi()
            fail("ignored the refusal")
        } catch (error: EntitlementException) {
            assertTrue(error.message!!.contains("1004"))
        }
    }
}
