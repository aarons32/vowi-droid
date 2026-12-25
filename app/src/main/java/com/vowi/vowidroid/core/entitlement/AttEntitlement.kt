package com.vowi.vowidroid.core.entitlement

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.vowi.vowidroid.core.sim.AkaChallenge
import com.vowi.vowidroid.core.sim.AkaResult
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.zip.GZIPOutputStream

/**
 * AT&T's entitlement web service, which stands in for TS.43 on their network. Their
 * carrier bundle sets EntitlementRequestViaWebService and names a host that answers
 * no TS.43 endpoint: it speaks this instead, a gzipped JSON exchange authenticated
 * by EAP-AKA against the SIM.
 *
 * Only the part that yields the carrier's own address page is here. That page takes
 * the civic address itself, so validating it and recording the emergency terms stay
 * with the carrier instead of being repeated against an undocumented API.
 */
object AttEntitlement {
    const val SERVICE_URL = "https://sentitlement2.mobile.att.net/WFC"

    /** The only host the carrier may send us to for the address page. */
    const val PORTAL_HOST = "attdashboard.wireless.att.com"

    const val SERVICE_VOWIFI = "vowifi"

    /** Response codes: the operation succeeded, or the SIM must answer first. */
    const val CODE_OK = 1000
    const val CODE_AKA_CHALLENGE = 1003

    const val MESSAGE_AUTHENTICATION = 1
    const val MESSAGE_OPERATION = 2

    /** Enough rounds for a challenge and one resynchronisation. */
    const val MAX_ROUNDS = 4

    fun deviceId(imei: String): String {
        val urn = "urn:gsma:imei:${imei.substring(0, 8)}-${imei.substring(8, 14)}-0"
        return Base64.getEncoder().encodeToString(urn.toByteArray(Charsets.US_ASCII))
    }

    fun gzip(value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(value) }
        return out.toByteArray()
    }

    /** True when the carrier's address page may be opened: its own host, over TLS, no credentials. */
    fun trustedPortal(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) &&
            parsed.host == PORTAL_HOST &&
            parsed.userInfo == null &&
            parsed.query == null &&
            parsed.fragment == null
    }
}

/**
 * The AT&T entitlement client for one line. [eapIdentity] is the NAI the SIM is known
 * by, [imei] is what the carrier keys the device on, and [aka] has the SIM answer a
 * challenge.
 */
class AttEntitlementClient(
    private val transport: HttpTransport,
    private val eapIdentity: String,
    private val imei: String,
    aka: (AkaChallenge) -> AkaResult,
) {
    private val responder = EapAkaResponder(eapIdentity, aka)
    private var akaToken: String = ""

    /**
     * Signs in with the SIM and asks for the address page, reported the way a TS.43
     * answer would be so the rest of the app does not care which kind of carrier it is.
     */
    fun queryVowifi(): VowifiEntitlement {
        if (imei.length != 15 || imei.any { it !in '0'..'9' }) {
            throw EntitlementException("AT&T needs this line's 15-digit IMEI; set it on the line first")
        }
        exchange(mutableListOf(authentication()))
        val fingerprint = operation("getMSISDN").string("service-fingerprint")
        if (fingerprint.isEmpty()) throw EntitlementException("the carrier returned no service fingerprint for this line")

        val services = operation("serviceEntitlementStatus") {
            add("service-list", JsonArray().apply { add(AttEntitlement.SERVICE_VOWIFI) })
        }
        val enabled = services.getAsJsonArray("service-entitlement").orEmpty().any {
            val item = it.asJsonObject
            item.string("service-name") == AttEntitlement.SERVICE_VOWIFI && item.int("entitlement-status") == AttEntitlement.CODE_OK
        }

        val location = operation("manageLocationAndTC") { addProperty("service-fingerprint", fingerprint) }
        val portal = location.string("server-url")
        val portalData = location.string("server-data")
        if (!AttEntitlement.trustedPortal(portal) || portalData.isEmpty()) {
            throw EntitlementException("the carrier did not offer a usable emergency address page")
        }
        val addressOnFile = location.bool("location-status")
        val termsAccepted = location.bool("tc-status")
        return VowifiEntitlement(
            entitlementStatus = if (enabled) Ts43.ENTITLEMENT_ENABLED else Ts43.ENTITLEMENT_DISABLED,
            addrStatus = if (addressOnFile) Ts43.STATUS_AVAILABLE else Ts43.STATUS_NOT_AVAILABLE,
            tcStatus = if (termsAccepted) Ts43.STATUS_AVAILABLE else Ts43.STATUS_NOT_AVAILABLE,
            provStatus = if (enabled) Ts43.PROVISIONING_PROVISIONED else Ts43.PROVISIONING_NOT_PROVISIONED,
            serviceFlowUrl = portal,
            // The page wants the carrier's one-time token as a form field, which is what the app posts.
            serviceFlowUserData = "token=" + URLEncoder.encode(portalData, "UTF-8"),
            messageForIncompatible = "",
            token = "",
            tokenValiditySeconds = 0,
            version = 0,
            versionValiditySeconds = 0,
            raw = location.toString(),
        )
    }

    private fun authentication(): JsonObject = JsonObject().apply {
        addProperty("message-id", AttEntitlement.MESSAGE_AUTHENTICATION)
        addProperty("method", "3gppAuthentication")
        addProperty("device-id", AttEntitlement.deviceId(imei))
        addProperty("device-type", 0)
        addProperty("os-type", 0)
        addProperty("device-name", "VowiDroid")
        addProperty("imsi-eap", eapIdentity)
        if (akaToken.isNotEmpty()) addProperty("aka-token", akaToken)
    }

    /** One operation alongside the authentication message, which the carrier answers as message 2. */
    private fun operation(method: String, extra: JsonObject.() -> Unit = {}): JsonObject {
        val request = JsonObject().apply {
            addProperty("message-id", AttEntitlement.MESSAGE_OPERATION)
            addProperty("method", method)
            addProperty("device-id", AttEntitlement.deviceId(imei))
            extra()
        }
        return exchange(mutableListOf(authentication(), request))
            .firstOrNull { it.int("message-id") == AttEntitlement.MESSAGE_OPERATION }
            ?: throw EntitlementException("the carrier did not answer the $method request")
    }

    /** Posts the messages, answering the SIM challenge for as long as the carrier keeps asking. */
    private fun exchange(requests: MutableList<JsonObject>): List<JsonObject> {
        repeat(AttEntitlement.MAX_ROUNDS) {
            val messages = post(requests)
            val authentication = messages.firstOrNull { it.int("message-id") == AttEntitlement.MESSAGE_AUTHENTICATION }
                ?: throw EntitlementException("the carrier omitted the SIM authentication result")
            val challenge = authentication.string("aka-challenge")
            if (challenge.isNotEmpty() && authentication.int("response-code") == AttEntitlement.CODE_AKA_CHALLENGE) {
                val packet = runCatching { Base64.getDecoder().decode(challenge) }.getOrNull()
                    ?: throw EntitlementException("the carrier's EAP-AKA challenge is not valid base64")
                val answer = responder.respond(packet)
                requests[0].addProperty("aka-challenge-rsp", Base64.getEncoder().encodeToString(answer.packet))
                authentication.string("aka-token").takeIf { it.isNotEmpty() }?.let { requests[0].addProperty("aka-token", it) }
                return@repeat
            }
            messages.firstOrNull { it.int("response-code") != AttEntitlement.CODE_OK }?.let {
                throw EntitlementException("the carrier refused request ${it.int("message-id")} with code ${it.int("response-code")}")
            }
            authentication.string("aka-token").takeIf { value -> value.isNotEmpty() }?.let { akaToken = it }
            return messages
        }
        throw EntitlementException("the carrier kept challenging the SIM after ${AttEntitlement.MAX_ROUNDS} rounds")
    }

    private fun post(requests: List<JsonObject>): List<JsonObject> {
        val payload = JsonArray().apply { requests.forEach { add(it) } }.toString().toByteArray(Charsets.UTF_8)
        val call = HttpCall(
            method = "POST",
            url = AttEntitlement.SERVICE_URL,
            // Accept-Encoding is left out so the connection unpacks any gzipped answer itself.
            headers = listOf(
                "Content-Type" to "application/json",
                "Content-Encoding" to "gzip",
                "Accept" to "application/json",
                "X-Generic-Protocol-Version" to "1.0",
            ),
            body = AttEntitlement.gzip(payload),
        )
        val reply = transport.exchange(call)
        if (reply.status !in 200..299) {
            throw EntitlementException("the carrier's entitlement service answered HTTP ${reply.status}")
        }
        val parsed = runCatching { JsonParser.parseString(reply.text) }.getOrNull()
            ?: throw EntitlementException("the carrier's entitlement service returned malformed JSON")
        if (!parsed.isJsonArray || parsed.asJsonArray.isEmpty) {
            throw EntitlementException("the carrier's entitlement service returned no messages")
        }
        return parsed.asJsonArray.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
    }
}

private fun JsonObject.string(name: String): String =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

private fun JsonObject.int(name: String): Int =
    get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() } ?: -1

private fun JsonObject.bool(name: String): Boolean =
    get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() } ?: false

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray()
