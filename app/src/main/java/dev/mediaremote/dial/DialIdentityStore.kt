package dev.mediaremote.dial

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal class LoungeScreen(val id: String, val secret: String) {
    init {
        require(id.isNotBlank() && secret.isNotBlank()) { "Incomplete Lounge credentials" }
    }

    companion object {
        fun parse(raw: String): LoungeScreen = runCatching {
            val json = JSONObject(raw)
            LoungeScreen(json.get("screenId") as String, json.get("screenIdSecret") as String)
        }.getOrNull() ?: error("Invalid Lounge screen credentials")
    }
}

internal object DialIdentityStore {
    private const val PREFS = "dial_youtube_receiver"
    private const val DEVICE_UUID = "device_uuid"
    private const val LOUNGE_DEVICE_ID = "lounge_device_id"
    private const val SCREEN_ID = "screen_id_music"
    private const val PID = "dial_pid"
    private const val SSDP_BOOT_ID = "ssdp_boot_id"
    private const val MAX_SSDP_BOOT_ID = 0x7fff_ffffL

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun deviceUuid(context: Context): String = stableUuid(context, DEVICE_UUID)

    fun loungeDeviceId(context: Context): String = stableUuid(context, LOUNGE_DEVICE_ID)

    fun pid(context: Context): String = stableUuid(context, PID)

    /**
     * DIAL control points use BOOTID to invalidate a route cached from a previous receiver
     * process. It must change monotonically when this receiver starts again, while the device UUID
     * itself remains stable so the Cast target keeps its name and Lounge identity.
     */
    fun nextSsdpBootId(context: Context): Long {
        val preferences = prefs(context)
        // The pre-BOOTID implementation advertised 1 forever. Start at 2 on an upgrade so the
        // first fixed build already invalidates a control point's cached route.
        val previous = preferences.getLong(SSDP_BOOT_ID, 1L)
        val next = if (previous in 1 until MAX_SSDP_BOOT_ID) previous + 1L else 1L
        preferences.edit().putLong(SSDP_BOOT_ID, next).apply()
        return next
    }

    // Store both fields together. An old ID alone cannot authenticate a pairing.
    private fun screenFile(context: Context) =
        AtomicFile(File(context.noBackupFilesDir, "lounge-screen.json"))

    @Synchronized
    fun screen(context: Context): LoungeScreen? = runCatching {
        LoungeScreen.parse(screenFile(context).readFully().decodeToString())
    }.getOrNull()

    @Synchronized
    fun saveScreen(context: Context, screen: LoungeScreen) {
        val file = screenFile(context)
        val data = JSONObject()
            .put("screenId", screen.id)
            .put("screenIdSecret", screen.secret)
        val stream = file.startWrite()
        try {
            stream.write(data.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        prefs(context).edit().remove(SCREEN_ID).apply()
    }

    private fun stableUuid(context: Context, key: String): String {
        val preferences = prefs(context)
        preferences.getString(key, null)
            ?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
            ?.let { return it }

        val generated = UUID.randomUUID().toString()
        preferences.edit().putString(key, generated).apply()
        return generated
    }
}
