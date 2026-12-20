package jp.nuits.echomuse.device

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Credentials for cloud integrations (SwitchBot, Nature Remo), kept in the app's private
 * storage as `files/integrations.json`. Never committed, never logged, never returned to Muse.
 *
 * Install from a PC (debug builds allow run-as):
 *   adb push integrations.json /data/local/tmp/integrations.json
 *   adb shell run-as jp.nuits.echomuse cp /data/local/tmp/integrations.json files/integrations.json
 *   adb shell rm /data/local/tmp/integrations.json
 *
 * Format: see docs/device-commands.md.
 */
object IntegrationSecrets {
    private const val FILE_NAME = "integrations.json"

    fun section(ctx: Context, name: String): JSONObject? {
        val f = File(ctx.filesDir, FILE_NAME)
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText()).optJSONObject(name)
        } catch (_: Exception) {
            null
        }
    }
}
