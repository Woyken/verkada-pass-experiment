package com.woyken.verkadapass.nfc

import android.app.KeyguardManager
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import com.woyken.verkadapass.data.NFC_AID_HEX
import com.woyken.verkadapass.data.NfcDiagnostics
import com.woyken.verkadapass.data.NfcKeyPair
import com.woyken.verkadapass.data.NfcKeyStore
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.computeNfcAuthTag
import com.woyken.verkadapass.data.deriveNfcSessionKeys
import com.woyken.verkadapass.data.encryptNfcUserId
import com.woyken.verkadapass.data.hexToByteArray
import com.woyken.verkadapass.data.toHex

/**
 * Android Host Card Emulation service that emulates the Verkada Pass NFC
 * credential for the reader, byte for byte like
 * `com.verkada.passapp.nfc.PassNfcCardService` in the official app.
 *
 * APDU exchange (all values from the official decompiled state machine):
 *
 * ```
 * 00 A4 04 00 07 A0 00 00 02 47 10 01        SELECT AID        -> 90 00
 * CL A AA 00 00  Lc [readerPk 32][serial]   authenticate      -> [tag 32][phonePk 32] 91 00
 * 80/81 55 00 00 00                          request user id   -> AES(userId) 91 00
 * 80/81 E0 00 00 01 00                       end transaction   -> 90 00
 * ```
 *
 * Error status words (identical to the official service):
 * - `0x9101` malformed command / service not ready
 * - `0x9102` AID mismatch
 * - `0x9103` wrong instruction for the current state
 * - `0x9104` wrong class (CLA) or device locked
 * - `0x9106` could not load the phone keypair
 *
 * CLA 0x80 tells the phone that "fast unlock" is enabled, so the app answers
 * even while the lock screen is showing. CLA 0x81 is the regular flow: if the
 * phone is locked the official app refuses to authenticate and asks the user to
 * unlock it.
 */
class VerkadaNfcService : HostApduService() {

    private enum class State {
        IDLE,
        AID_VERIFIED,
        AUTHENTICATED,
        USER_ID_SHARED,
    }

    private val lock = Any()
    private var state = State.IDLE

    private var userId: String? = null
    private var keyPair: NfcKeyPair? = null
    private var txKey: ByteArray? = null
    private var encryptedUserId: ByteArray? = null
    private var readerSerial: String? = null
    private var readerType: String = "DML"

    override fun onCreate() {
        super.onCreate()
        NfcDiagnostics.record(applicationContext, "NFC HCE service created (AID $NFC_AID_HEX).")
    }

    override fun onDestroy() {
        NfcDiagnostics.record(applicationContext, "NFC HCE service destroyed.")
        super.onDestroy()
    }

    override fun onDeactivated(reason: Int) {
        val why = when (reason) {
            DEACTIVATION_LINK_LOSS -> "link loss"
            DEACTIVATION_DESELECTED -> "deselected"
            else -> "reason=$reason"
        }
        NfcDiagnostics.recordApdu(applicationContext, "Reader deactivated ($why).")
        synchronized(lock) { resetInteraction() }
    }

    override fun processCommandApdu(apdu: ByteArray?, extras: Bundle?): ByteArray {
        synchronized(lock) {
            return try {
                handleApdu(apdu)
            } catch (e: Throwable) {
                NfcDiagnostics.record(applicationContext, "APDU handling failed: ${e.javaClass.simpleName}: ${e.message}")
                resetInteraction()
                sw(SW_MALFORMED)
            }
        }
    }

    private fun handleApdu(apdu: ByteArray?): ByteArray {
        val context = applicationContext
        if (apdu == null || apdu.size < 5) {
            NfcDiagnostics.record(context, "Malformed APDU (${apdu?.size ?: 0} bytes).")
            return sw(SW_MALFORMED)
        }

        val cla = apdu[0].toInt() and 0xff
        val ins = apdu[1].toInt() and 0xff
        val p1 = apdu[2].toInt() and 0xff
        val p2 = apdu[3].toInt() and 0xff
        val lc = apdu[4].toInt() and 0xff

        // Same parser as ih.b.o: INS 0x55 never carries data; A4/AA/E0 carry Lc bytes.
        if (ins != 0x55 && ins != 0xA4 && ins != 0xAA && ins != 0xE0) {
            NfcDiagnostics.record(context, "Unknown INS 0x%02X (state=$state).".format(ins))
            return sw(SW_MALFORMED)
        }
        val data = if (ins == 0x55) {
            ByteArray(0)
        } else {
            if (apdu.size < 5 + lc) {
                NfcDiagnostics.record(context, "APDU length mismatch: got ${apdu.size}, need ${5 + lc}.")
                return sw(SW_MALFORMED)
            }
            apdu.copyOfRange(5, 5 + lc)
        }

        NfcDiagnostics.recordApdu(
            context,
            "APDU cla=0x%02X ins=0x%02X p1=0x%02X p2=0x%02X data=%d state=%s"
                .format(cla, ins, p1, p2, data.size, state),
        )

        return when (state) {
            State.IDLE -> handleIdle(cla, ins, data)
            State.AID_VERIFIED -> handleAidVerified(cla, ins, data)
            State.AUTHENTICATED -> handleAuthenticated(cla, ins, data)
            State.USER_ID_SHARED -> handleUserIdShared(cla, ins, data)
        }
    }

    /** Official `hp.j`: only SELECT AID with CLA 0x00 is accepted. */
    private fun handleIdle(cla: Int, ins: Int, data: ByteArray): ByteArray {
        if (cla != 0x00) {
            NfcDiagnostics.record(applicationContext, "IDLE: invalid CLA 0x%02X.".format(cla))
            return sw(SW_INVALID_CLA)
        }
        if (ins != 0xA4) {
            NfcDiagnostics.record(applicationContext, "IDLE: invalid INS 0x%02X.".format(ins))
            return sw(SW_INVALID_INS)
        }
        val expectedAid = NFC_AID_HEX.hexToByteArray()
        if (!data.contentEquals(expectedAid)) {
            NfcDiagnostics.record(applicationContext, "IDLE: AID mismatch (got ${data.toHex()}).")
            return sw(SW_AID_MISMATCH)
        }
        NfcDiagnostics.record(applicationContext, "IDLE: AID verified, reader selected the Verkada Pass applet.")
        state = State.AID_VERIFIED
        return sw(SW_OK)
    }

    /** Official `hp.i`: INS 0xAA carries `[reader public key 32][reader serial]`. */
    private fun handleAidVerified(cla: Int, ins: Int, data: ByteArray): ByteArray {
        val context = applicationContext
        if (ins != 0xAA) {
            NfcDiagnostics.record(context, "AID_VERIFIED: invalid INS 0x%02X.".format(ins))
            return sw(SW_INVALID_INS)
        }
        if (data.size < 32) {
            NfcDiagnostics.record(context, "AID_VERIFIED: auth data too short (${data.size} bytes).")
            return sw(SW_MALFORMED)
        }

        val readerPublicKey = data.copyOfRange(0, 32)
        val readerSerialBytes = data.copyOfRange(32, data.size)
        val serialText = readerSerialBytes.toString(Charsets.UTF_8).trimEnd('\u0000', ' ')

        val session = SessionStore.peekCachedSession(context)
        if (session == null) {
            NfcDiagnostics.record(context, "AID_VERIFIED: no logged-in session; cannot answer.")
            return sw(SW_INVALID_CLA)
        }
        val currentUserId = session.userId
        val keys = NfcKeyStore.getOrCreate(context, currentUserId)

        // Lock screen gate: official app answers while locked only for CLA 0x80
        // (org fast-unlock enabled). CLA 0x81 asks the user to unlock the phone.
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (cla != 0x80 && keyguard.isKeyguardLocked) {
            if (cla == 0x81) {
                NfcDiagnostics.record(
                    context,
                    "AID_VERIFIED: phone locked and reader sent CLA 0x81 (fast unlock off). " +
                        "Unlock the phone and tap again.",
                )
            } else {
                NfcDiagnostics.record(
                    context,
                    "AID_VERIFIED: phone locked and CLA 0x%02X is not allowed on the lock screen.".format(cla),
                )
            }
            return sw(SW_INVALID_CLA)
        }

        val (_, tx) = try {
            deriveNfcSessionKeys(keys, readerPublicKey)
        } catch (e: Throwable) {
            NfcDiagnostics.record(context, "AID_VERIFIED: session key derivation failed: ${e.message}")
            return sw(SW_NO_KEY)
        }
        val authTag = computeNfcAuthTag(readerSerialBytes, tx)

        this.userId = currentUserId
        this.keyPair = keys
        this.txKey = tx
        this.readerSerial = serialText
        this.readerType = readerTypeFor(serialText)
        this.encryptedUserId = try {
            encryptNfcUserId(tx, currentUserId)
        } catch (e: Throwable) {
            NfcDiagnostics.record(context, "AID_VERIFIED: user id encryption failed: ${e.message}")
            null
        }
        state = State.AUTHENTICATED

        NfcDiagnostics.record(
            context,
            "AUTH: reader='$serialText' (${readerType}), phoneKey=${keys.shortFingerprint}, " +
                "tag=${authTag.toHex().take(16)}…, registered=${NfcKeyStore.isRegistered(context, currentUserId, keys)}",
        )
        return authTag + keys.publicKey + sw(SW_OK)
    }

    /** Official `aa.i`: INS 0x55 returns the AES-encrypted user id. */
    private fun handleAuthenticated(cla: Int, ins: Int, data: ByteArray): ByteArray {
        val context = applicationContext
        if (cla != 0x80 && cla != 0x81) {
            NfcDiagnostics.record(context, "AUTHENTICATED: invalid CLA 0x%02X.".format(cla))
            return sw(SW_INVALID_CLA)
        }
        if (ins == 0xE0) {
            // Be tolerant if a reader skips the user-id exchange and closes directly.
            NfcDiagnostics.record(context, "AUTHENTICATED: reader ended transaction without user id request.")
            return finishTransaction(data)
        }
        if (ins != 0x55) {
            NfcDiagnostics.record(context, "AUTHENTICATED: invalid INS 0x%02X.".format(ins))
            return sw(SW_INVALID_INS)
        }
        val encrypted = encryptedUserId ?: return sw(SW_NO_KEY)
        NfcDiagnostics.record(context, "AUTHENTICATED: returning AES-encrypted user id (${encrypted.size} bytes).")
        state = State.USER_ID_SHARED
        return encrypted + sw(SW_OK)
    }

    /** Official `aa.m`: INS 0xE0 closes the interaction; data[0] is the reader status. */
    private fun handleUserIdShared(cla: Int, ins: Int, data: ByteArray): ByteArray {
        val context = applicationContext
        if (cla != 0x80 && cla != 0x81) {
            NfcDiagnostics.record(context, "USER_ID_SHARED: invalid CLA 0x%02X.".format(cla))
            return sw(SW_INVALID_CLA)
        }
        if (ins != 0xE0) {
            NfcDiagnostics.record(context, "USER_ID_SHARED: invalid INS 0x%02X.".format(ins))
            return sw(SW_INVALID_INS)
        }
        return finishTransaction(data)
    }

    private fun finishTransaction(data: ByteArray): ByteArray {
        val context = applicationContext
        val status = data.firstOrNull()?.toInt()?.and(0xff)
        val success = status == 0
        val detail = buildString {
            append("serial=")
            append(readerSerial ?: "?")
            append(", reader=")
            append(readerType)
            append(", status=")
            append(status?.let { "0x%02X".format(it) } ?: "missing")
            append(", userId=")
            append(userId ?: "?")
        }
        if (success) {
            NfcDiagnostics.recordTap(context, success = true, detail = detail)
        } else {
            val reason = when (status) {
                1 -> "malformed data"
                2 -> "generate shared secret error"
                3 -> "verify auth tag error"
                4 -> "user id decryption error"
                null -> "missing status byte"
                else -> "unknown reader error"
            }
            NfcDiagnostics.recordTap(context, success = false, detail = "$detail ($reason)")
        }
        resetInteraction()
        return sw(SW_OK)
    }

    private fun resetInteraction() {
        state = State.IDLE
        txKey = null
        encryptedUserId = null
        userId = null
        keyPair = null
        readerSerial = null
        readerType = "DML"
    }

    private fun readerTypeFor(serial: String): String = when {
        serial.startsWith("TYL") -> "AD31"
        serial.startsWith("GAN") -> "AD32"
        serial.startsWith("GXP") -> "AD33"
        else -> "AD34"
    }

    private fun sw(status: Int): ByteArray =
        byteArrayOf(0x91.toByte(), (status and 0xff).toByte())

    companion object {
        private const val SW_OK = 0x00
        private const val SW_MALFORMED = 0x01
        private const val SW_AID_MISMATCH = 0x02
        private const val SW_INVALID_INS = 0x03
        private const val SW_INVALID_CLA = 0x04
        private const val SW_NO_KEY = 0x06
    }
}
