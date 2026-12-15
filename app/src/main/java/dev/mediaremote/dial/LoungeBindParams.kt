package dev.mediaremote.dial

import android.net.Uri
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

internal class LoungeBindParams(
    private val deviceId: String,
    private val screenName: String,
    private val modelName: String,
    private val queryEncoder: (Map<String, String>) -> String = ::encode,
) {
    private var loungeIdToken: String? = null
    private var screenSecret: String? = null

    @Synchronized
    fun setCredentials(token: String, secret: String) {
        require(token.isNotBlank() && secret.isNotBlank())
        loungeIdToken = token
        screenSecret = secret
    }
    @Volatile var sid: String? = null
    @Volatile var gsessionId: String? = null
    @Volatile var aid: Int = -1
        private set

    private var rid: Int = Random.nextInt(41_000, 50_000)

    @Synchronized
    fun updateFrom(message: LoungeMessage) {
        when (message.name) {
            "c" -> {
                val array = message.payload as? org.json.JSONArray
                sid = array?.optString(0)?.takeIf { it.isNotBlank() }
            }
            "S" -> gsessionId = message.payload?.toString()?.takeIf { it.isNotBlank() }
        }
        aid = maxOf(aid, message.aid)
    }

    @Synchronized
    fun resetForNewSession() {
        sid = null
        gsessionId = null
        aid = -1
    }

    @Synchronized
    fun initSessionQuery(): String {
        val token = requireNotNull(loungeIdToken) { "Missing lounge token" }
        return queryEncoder(
            common(token) + mapOf(
                "deviceInfo" to deviceInfo().toString(),
                "RID" to (rid++).toString(),
                "CVER" to "1",
            ),
        )
    }

    @Synchronized
    fun rpcQuery(): String {
        val token = requireNotNull(loungeIdToken) { "Missing lounge token" }
        val currentSid = requireNotNull(sid) { "Missing SID" }
        val currentGsession = requireNotNull(gsessionId) { "Missing gsessionid" }
        return queryEncoder(
            common(token) + mapOf(
                "RID" to "rpc",
                "SID" to currentSid,
                "CI" to "0",
                "AID" to aid.toString(),
                "gsessionid" to currentGsession,
                "TYPE" to "xmlhttp",
            ),
        )
    }

    @Synchronized
    fun sendMessageQuery(responseAid: Int?): String {
        val token = requireNotNull(loungeIdToken) { "Missing lounge token" }
        val currentSid = requireNotNull(sid) { "Missing SID" }
        val currentGsession = requireNotNull(gsessionId) { "Missing gsessionid" }
        // AID acknowledges arrays received from the server, not outgoing state messages.
        // handleIncoming runs only after updateFrom, so a response must never advance this cursor.
        check(responseAid == null || responseAid <= aid) { "Cannot acknowledge an unreceived Lounge array" }
        return queryEncoder(
            common(token) + mapOf(
                "deviceInfo" to deviceInfo().toString(),
                "SID" to currentSid,
                "RID" to (rid++).toString(),
                "AID" to aid.toString(),
                "gsessionid" to currentGsession,
            ),
        )
    }

    private fun common(token: String): Map<String, String> = linkedMapOf(
        "device" to "LOUNGE_SCREEN",
        "id" to deviceId,
        "obfuscatedGaiaId" to "",
        "name" to screenName,
        "app" to "ytcr",
        "theme" to "m",
        "capabilities" to "dsp,mic,dpa,ntb",
        "cst" to "m",
        "mdxVersion" to "2",
        "loungeIdToken" to token,
        "screenIdSecret" to requireNotNull(screenSecret),
        "enforce_screen_id_secret_validation" to "true",
        "VER" to "8",
        "v" to "2",
        "zx" to UUID.randomUUID().toString().replace("-", "").take(12),
        "t" to "1",
    )

    private fun deviceInfo(): JSONObject = JSONObject()
        .put("brand", "YT Music Remote")
        .put("model", modelName)
        .put("year", 0)
        // Keep the TVHTML5 identity used by the established Lounge receiver implementation.
        .put("os", "Windows")
        .put("osVersion", "10.0")
        .put("chipset", "")
        .put("clientName", "TVHTML5")
        .put("dialAdditionalDataSupportLevel", "unsupported")
        .put("mdxDialServerType", "MDX_DIAL_SERVER_TYPE_UNKNOWN")

    companion object {
        fun encode(values: Map<String, String>): String = values.entries.joinToString("&") { (key, value) ->
            "${Uri.encode(key)}=${Uri.encode(value)}"
        }
    }
}
