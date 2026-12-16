package com.woyken.verkadapass.data

import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

class VerkadaApi {

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val LOGIN_URL = "https://vprovision.command.verkada.com/user/login"
        private const val MAGIC_LINK_URL = "https://vauth.command.verkada.com/auth/magic"
        private const val ACCESS_POINTS_URL = "https://vcerberus.command.verkada.com/access/v2/user/pass/unlockables/1"
        private const val UNLOCK_URL_TEMPLATE = "https://vcerberus.command.verkada.com/access/v2/user/virtual_device/%s/unlock"
        private const val AUTH_KEYS_URL_TEMPLATE = "https://vcerberus.command.verkada.com/%s/keys"
        private const val APP_INIT_URL = "https://vappinit.command.verkada.com/app/v2/init"

        /** Cache only building/floor names per org; never the rest of app-init. */
        private val placeCache = ConcurrentHashMap<String, Map<String, DoorPlace>>()
    }

    private data class DoorPlace(
        val buildingId: String,
        val buildingName: String,
        val floorName: String,
        val sortOrder: Int,
    )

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

    /**
     * Building/floor names from app-init. Only `buildings` and `floors` are
     * extracted; the response also contains org data that is deliberately not
     * kept.
     */
    private fun fetchPlaces(session: SessionData): Map<String, DoorPlace> {
        placeCache[session.organizationId]?.let { return it }
        val responseBody = post(APP_INIT_URL, "{}", session.authHeaders())
        val obj = json.parseToJsonElement(responseBody).jsonObject
        val buildingNames = obj["buildings"]?.jsonArray?.mapNotNull { element ->
            val building = element.jsonObject
            val id = building["buildingId"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val name = building["name"]?.jsonPrimitive?.contentOrNull ?: ""
            id to name
        }?.toMap() ?: emptyMap()
        val floors = obj["floors"]?.jsonArray?.mapNotNull { element ->
            val floor = element.jsonObject
            val floorId = floor["floorId"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val buildingId = floor["buildingId"]?.jsonPrimitive?.contentOrNull ?: ""
            val name = floor["name"]?.jsonPrimitive?.contentOrNull ?: ""
            val sortOrder = floor["sortOrder"]?.jsonPrimitive?.intOrNull ?: 0
            floorId to DoorPlace(
                buildingId = buildingId,
                buildingName = buildingNames[buildingId] ?: "",
                floorName = name,
                sortOrder = sortOrder,
            )
        }?.toMap() ?: emptyMap()
        if (floors.isNotEmpty()) {
            placeCache[session.organizationId] = floors
        }
        return floors
    }

    suspend fun listDoors(session: SessionData): Result<List<DoorItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val places = runCatching { fetchPlaces(session) }.getOrDefault(emptyMap())
            val body = """{"organizationId":"${session.organizationId}"}"""
            val headers = session.authHeaders()
            val responseBody = post(ACCESS_POINTS_URL, body, headers)
            val obj = json.parseToJsonElement(responseBody).jsonObject
            val unlockables = obj["unlockables"]?.jsonObject ?: obj["accessPoints"]?.jsonObject
                ?: throw RuntimeException("No unlockables in response")
            val doors = unlockables["doors"]?.jsonArray ?: throw RuntimeException("No doors array")
            doors.map { element ->
                val door = element.jsonObject
                val readerSerials = door["readerPeripherals"]?.jsonArray?.mapNotNull { peripheral ->
                    peripheral.jsonObject["serialNumber"]?.jsonPrimitive?.contentOrNull
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } ?: emptyList()
                val floorId = door["floorId"]?.jsonPrimitive?.contentOrNull ?: ""
                val place = places[floorId]
                DoorItem(
                    accessPointId = (door["doorId"] ?: door["accessPointId"] ?: door["id"])
                        ?.jsonPrimitive?.content ?: "",
                    name = door["name"]?.jsonPrimitive?.content ?: "Unknown Door",
                    location = door["location"]?.jsonPrimitive?.content ?: "",
                    readerSerials = readerSerials,
                    floorId = floorId,
                    accessControllerId = door["accessControllerId"]?.jsonPrimitive?.contentOrNull ?: "",
                    buildingId = place?.buildingId ?: "",
                    buildingName = place?.buildingName ?: "",
                    floorName = place?.floorName ?: "",
                    floorSortOrder = place?.sortOrder ?: 0,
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
}

