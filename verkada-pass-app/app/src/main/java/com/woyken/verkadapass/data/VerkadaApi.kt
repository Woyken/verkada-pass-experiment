package com.woyken.verkadapass.data

import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

class VerkadaApi {

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val LOGIN_URL = "https://vprovision.command.verkada.com/user/login"
        private const val MAGIC_LINK_URL = "https://vauth.command.verkada.com/auth/magic"
        private const val ACCESS_POINTS_URL = "https://vcerberus.command.verkada.com/access/v2/user/pass/unlockables/1"
        private const val UNLOCK_URL_TEMPLATE = "https://vcerberus.command.verkada.com/access/v2/user/virtual_device/%s/unlock"
        private const val AUTH_KEYS_URL_TEMPLATE = "https://vcerberus.command.verkada.com/%s/keys"
        private const val ORG_CONFIG_URL = "https://vcerberus.command.verkada.com/organization/config/get"
        private const val USER_PROFILE_URL_TEMPLATE = "https://vcerberus.command.verkada.com/user/%s"
    }

    data class MagicLinkParams(
        val magicToken: String,
        val entityId: String,
        val userEmail: String,
        val orgShortName: String,
    )

    fun parseMagicLinkUrl(url: String): MagicLinkParams {
        val uri = Uri.parse(url)
        return MagicLinkParams(
            magicToken = uri.getQueryParameter("magicToken") ?: throw IllegalArgumentException("Missing magicToken"),
            entityId = uri.getQueryParameter("entityId") ?: throw IllegalArgumentException("Missing entityId"),
            userEmail = URLDecoder.decode(uri.getQueryParameter("userEmail") ?: "", "UTF-8"),
            orgShortName = uri.getQueryParameter("orgShortName") ?: "",
        )
    }

    private fun post(urlString: String, body: String, headers: Map<String, String> = emptyMap()): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.doOutput = true
        conn.connectTimeout = 30_000
        conn.readTimeout = 30_000
        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
        val code = conn.responseCode
        val responseBody = if (code in 200..299) {
            conn.inputStream.bufferedReader().readText()
        } else {
            val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
            throw RuntimeException("HTTP $code: $err")
        }
        conn.disconnect()
        return responseBody
    }

    private fun get(urlString: String, headers: Map<String, String> = emptyMap()): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.connectTimeout = 30_000
        conn.readTimeout = 30_000
        val code = conn.responseCode
        val responseBody = if (code in 200..299) {
            conn.inputStream.bufferedReader().readText()
        } else {
            val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
            throw RuntimeException("HTTP $code: $err")
        }
        conn.disconnect()
        return responseBody
    }

    suspend fun requestMagicLink(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            post(MAGIC_LINK_URL, """{"email":"$email","tokenScopeTypes":["PASS_APP"]}""")
            Unit
        }
    }

    suspend fun redeemMagicLink(params: MagicLinkParams): Result<SessionData> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildString {
                append("{")
                append("\"email\":\"${params.userEmail}\",")
                append("\"magicToken\":\"${params.magicToken}\",")
                append("\"tokenScopeTypes\":[\"PASS_APP\"],")
                append("\"entityId\":\"${params.entityId}\",")
                append("\"orgShortName\":\"${params.orgShortName}\",")
                append("\"appNotificationToken\":null,")
                append("\"notificationPermissions\":null")
                append("}")
            }
            val responseBody = post(LOGIN_URL, body)
            val obj = json.parseToJsonElement(responseBody).jsonObject
            SessionData(
                userToken = obj["userToken"]?.jsonPrimitive?.content ?: throw RuntimeException("No userToken"),
                organizationId = obj["organizationId"]?.jsonPrimitive?.content ?: throw RuntimeException("No organizationId"),
                userId = obj["userId"]?.jsonPrimitive?.content ?: params.entityId,
                email = params.userEmail,
                orgShortName = params.orgShortName,
            )
        }
    }

    suspend fun listDoors(session: SessionData): Result<List<DoorItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val body = """{"organizationId":"${session.organizationId}"}"""
            val headers = session.authHeaders()
            val responseBody = post(ACCESS_POINTS_URL, body, headers)
            val obj = json.parseToJsonElement(responseBody).jsonObject
            val unlockables = obj["unlockables"]?.jsonObject ?: obj["accessPoints"]?.jsonObject
                ?: throw RuntimeException("No unlockables in response")
            val doors = unlockables["doors"]?.jsonArray ?: throw RuntimeException("No doors array")
            doors.map { element ->
                val door = element.jsonObject
                DoorItem(
                    accessPointId = (door["doorId"] ?: door["accessPointId"] ?: door["id"])
                        ?.jsonPrimitive?.content ?: "",
                    name = door["name"]?.jsonPrimitive?.content ?: "Unknown Door",
                    location = door["location"]?.jsonPrimitive?.content ?: "",
                )
            }
        }
    }

    suspend fun unlockDoor(session: SessionData, accessPointId: String): Result<UnlockResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = String.format(UNLOCK_URL_TEMPLATE, accessPointId)
            val body = """{"unlockMethod":"nearby"}"""
            val headers = session.authHeaders()
            val responseBody = post(url, body, headers)
            val obj = json.parseToJsonElement(responseBody).jsonObject
            UnlockResult(
                success = true,
                duration = obj["duration"]?.jsonPrimitive?.double,
            )
        }
    }

    /**
     * Keys already registered with the backend. `GET /{organizationId}/keys`
     * returns `{"keys":[{"fingerprint":"…","keyType":"…"}]}`.
     */
    suspend fun listRegisteredKeys(session: SessionData): Result<List<RegisteredAuthKey>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = String.format(AUTH_KEYS_URL_TEMPLATE, session.organizationId)
                val responseBody = get(url, session.authHeaders())
                val obj = json.parseToJsonElement(responseBody).jsonObject
                val keys = obj["keys"]?.jsonArray ?: return@runCatching emptyList()
                keys.mapNotNull { element ->
                    val key = element.jsonObject
                    RegisteredAuthKey(
                        fingerprint = key["fingerprint"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                        keyType = key["keyType"]?.jsonPrimitive?.content ?: "",
                    )
                }
            }
        }

    /**
     * Ensures the device X25519 public key is registered for NFC unlock.
     *
     * Reproduced from the official app (`RegisterPublicNfcKeyRequest`):
     * `POST /{organizationId}/keys` with `keyType = ANDROID_NFC_PUBLIC_KEY_ED25519`
     * and the lowercase-hex public key. The reader gets the key from the backend,
     * so skipping this step makes the reader reject the tap.
     *
     * @return true when a new key was registered, false when it already existed.
     */
    suspend fun ensureNfcKeyRegistered(
        session: SessionData,
        publicKeyHex: String,
        fingerprint: String,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val existing = listRegisteredKeys(session).getOrElse { emptyList() }
            if (existing.any { it.fingerprint == fingerprint && it.keyType == NFC_KEY_TYPE }) {
                return@runCatching false
            }

            val url = String.format(AUTH_KEYS_URL_TEMPLATE, session.organizationId)
            val body = buildJsonObject {
                put("publicKey", publicKeyHex)
                put("platform", NFC_KEY_PLATFORM)
                put("version", Build.VERSION.RELEASE ?: "")
                put("make", Build.MANUFACTURER ?: "")
                put("model", Build.MODEL ?: "")
                put("name", Build.MODEL ?: "")
                put("keyType", NFC_KEY_TYPE)
            }.toString()
            post(url, body, session.authHeaders())
            true
        }
    }

    /** Same registration flow with `BLE_UNLOCK_PUBLIC_KEY_ED25519`. */
    suspend fun ensureBleKeyRegistered(
        session: SessionData,
        publicKeyHex: String,
        fingerprint: String,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val existing = listRegisteredKeys(session).getOrElse { emptyList() }
            if (existing.any { it.fingerprint == fingerprint && it.keyType == BLE_KEY_TYPE }) {
                return@runCatching false
            }

            val url = String.format(AUTH_KEYS_URL_TEMPLATE, session.organizationId)
            val body = buildJsonObject {
                put("publicKey", publicKeyHex)
                put("platform", BLE_KEY_PLATFORM)
                put("version", Build.VERSION.RELEASE ?: "")
                put("make", Build.MANUFACTURER ?: "")
                put("model", Build.MODEL ?: "")
                put("name", Build.MODEL ?: "")
                put("keyType", BLE_KEY_TYPE)
            }.toString()
            post(url, body, session.authHeaders())
            true
        }
    }

    /**
     * Best-effort read of the server-side NFC gates so the UI can explain a
     * rejected tap: org `mobileNfcUnlockEnabled` / `mobileNfcFastUnlockEnabled`
     * and the user's `nfcAccessAllowed`. Unknown JSON shapes are ignored instead
     * of failing the whole NFC setup.
     */
    suspend fun fetchNfcAccessInfo(session: SessionData): Result<NfcAccessInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawFlags = mutableMapOf<String, String>()
                var orgNfc: Boolean? = null
                var fastUnlock: Boolean? = null

                runCatching {
                    val body = buildJsonObject {
                        put("organizationId", session.organizationId)
                    }.toString()
                    val responseBody = post(ORG_CONFIG_URL, body, session.authHeaders())
                    val params = json.parseToJsonElement(responseBody)
                        .jsonObject["organizationConfigParams"]?.jsonArray
                    params?.forEach { element ->
                        val param = element.jsonObject
                        val name = param["paramName"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        if (!name.contains("nfc", ignoreCase = true)) return@forEach
                        val value = param["paramValue"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        rawFlags[name] = value
                        val normalized = name.lowercase().filter { it.isLetterOrDigit() }
                        val enabled = value.toBooleanFlag()
                        if (normalized.contains("fast")) {
                            fastUnlock = enabled
                        } else if (normalized.contains("unlock") || normalized.contains("enabled")) {
                            orgNfc = enabled
                        }
                    }
                }

                var userNfc: Boolean? = null
                runCatching {
                    val responseBody = get(
                        String.format(USER_PROFILE_URL_TEMPLATE, session.organizationId),
                        session.authHeaders(),
                    )
                    val users = json.parseToJsonElement(responseBody).jsonObject["users"]?.jsonArray
                        ?: return@runCatching
                    val objects = users.map { it.jsonObject }
                    val user = objects.firstOrNull {
                        it["userId"]?.jsonPrimitive?.contentOrNull == session.userId
                    } ?: objects.firstOrNull()
                    val methods = user?.get("accessMethods")?.jsonObject ?: return@runCatching
                    val entry = methods.entries.firstOrNull { it.key.contains("nfc", ignoreCase = true) }
                        ?: return@runCatching
                    userNfc = entry.value.jsonPrimitive.contentOrNull?.toBooleanFlag()
                }

                NfcAccessInfo(
                    orgNfcEnabled = orgNfc,
                    fastUnlockEnabled = fastUnlock,
                    userNfcAllowed = userNfc,
                    rawNfcFlags = rawFlags,
                )
            }
        }
}

private fun String.toBooleanFlag(): Boolean? = when (trim().lowercase()) {
    "true", "1", "on", "enabled", "yes" -> true
    "false", "0", "off", "disabled", "no" -> false
    else -> null
}

