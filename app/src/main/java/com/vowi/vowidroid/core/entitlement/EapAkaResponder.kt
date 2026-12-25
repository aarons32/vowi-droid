package com.vowi.vowidroid.core.entitlement

import com.vowi.vowidroid.core.ike.EapAka
import com.vowi.vowidroid.core.ike.EapPacket
import com.vowi.vowidroid.core.ike.IkeException
import com.vowi.vowidroid.core.sim.AkaChallenge
import com.vowi.vowidroid.core.sim.AkaMacFailureException
import com.vowi.vowidroid.core.sim.AkaResult
import com.vowi.vowidroid.core.util.concat
import com.vowi.vowidroid.core.util.constantTimeEquals
import com.vowi.vowidroid.core.util.u8

/**
 * Has the SIM answer an EAP-AKA challenge carried over HTTP. Shared by the carriers
 * that relay EAP through TS.43 and by those with an entitlement web service of their
 * own. [eapIdentity] is the NAI the session keys are derived against.
 */
class EapAkaResponder(
    private val eapIdentity: String,
    private val aka: (AkaChallenge) -> AkaResult,
) {
    class Answer(val packet: ByteArray, val synchronizationFailure: Boolean)

    /** Has the SIM answer one EAP-Request/AKA-Challenge; the response carries AT_RES and AT_MAC, or AT_AUTS. */
    fun respond(encoded: ByteArray): Answer {
        val packet = try {
            EapAka.parsePacket(encoded)
        } catch (error: IkeException) {
            throw EntitlementException("the entitlement server's EAP-AKA challenge is malformed: ${error.message}", cause = error)
        }
        if (packet.code != EapAka.CODE_REQUEST || packet.type != EapAka.TYPE_AKA || packet.data.size < 3 || packet.data.u8(0) != EapAka.SUBTYPE_CHALLENGE) {
            throw EntitlementException("the entitlement server sent something other than an EAP-AKA challenge")
        }
        val attributes = try {
            EapAka.parseAttributes(packet.data.copyOfRange(3, packet.data.size))
        } catch (error: IkeException) {
            throw EntitlementException("the entitlement server's EAP-AKA challenge is malformed: ${error.message}", cause = error)
        }
        val rand = attributes.firstOrNull { it.type == EapAka.AT_RAND }?.raw?.takeIf { it.size == 20 }?.copyOfRange(4, 20)
        val autn = attributes.firstOrNull { it.type == EapAka.AT_AUTN }?.raw?.takeIf { it.size == 20 }?.copyOfRange(4, 20)
        if (rand == null || autn == null) throw EntitlementException("the entitlement server's EAP-AKA challenge has no RAND and AUTN")
        val result = try {
            aka(AkaChallenge(rand, autn))
        } catch (error: AkaMacFailureException) {
            throw EntitlementException("the SIM rejected the entitlement server's challenge (MAC failure)", cause = error)
        } catch (error: EntitlementException) {
            throw error
        } catch (error: Exception) {
            throw EntitlementException("the SIM could not answer the entitlement server: ${error.message}", cause = error)
        }
        if (result.synchronizationFailure) {
            val auts = result.auts ?: ByteArray(0)
            if (auts.size != 14) throw EntitlementException("the SIM reported a synchronization failure without a 14-byte AUTS")
            val data = concat(byteArrayOf(EapAka.SUBTYPE_SYNCHRONIZATION_FAILURE.toByte(), 0, 0), EapAka.marshalAttribute(EapAka.AT_AUTS, auts))
            return Answer(EapAka.marshalPacket(EapPacket(EapAka.CODE_RESPONSE, packet.identifier, EapAka.TYPE_AKA, data)), true)
        }
        if (result.res.size < 4 || result.res.size > 16) throw EntitlementException("the SIM returned a RES of ${result.res.size} bytes")
        val keys = EapAka.deriveKeys(eapIdentity.toByteArray(Charsets.US_ASCII), result.ik, result.ck)
        // The server's MAC proves it holds the same keys; a server that sends none is still answered, as Android does.
        val serverMac = attributes.firstOrNull { it.type == EapAka.AT_MAC }
        if (serverMac != null) {
            if (serverMac.raw.size != 20) throw EntitlementException("the entitlement server's EAP-AKA challenge has a malformed MAC")
            val zeroed = EapAka.marshalPacket(packet)
            val offset = 5 + 3 + serverMac.offset + 4
            for (index in offset until offset + 16) zeroed[index] = 0
            if (!constantTimeEquals(EapAka.mac(keys.kAut, zeroed), serverMac.raw.copyOfRange(4, 20))) {
                throw EntitlementException("the entitlement server's EAP-AKA challenge has an invalid MAC")
            }
        }
        val resValue = concat(byteArrayOf(((result.res.size * 8) ushr 8).toByte(), (result.res.size * 8).toByte()), result.res)
        val data = concat(
            byteArrayOf(EapAka.SUBTYPE_CHALLENGE.toByte(), 0, 0),
            EapAka.marshalAttribute(EapAka.AT_RES, resValue),
            EapAka.marshalAttribute(EapAka.AT_MAC, ByteArray(18)),
        )
        val response = EapAka.marshalPacket(EapPacket(EapAka.CODE_RESPONSE, packet.identifier, EapAka.TYPE_AKA, data))
        // AT_MAC is the last attribute, so the MAC fills the final 16 bytes.
        System.arraycopy(EapAka.mac(keys.kAut, response), 0, response, response.size - 16, 16)
        return Answer(response, false)
    }
}
