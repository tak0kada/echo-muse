package jp.nuits.echomuse.device

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Credentials for external device integrations, kept in the app's private storage as
 * `files/integrations.json`. Never committed, never logged, never returned to Muse.
 * Each integration defines the section it reads.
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
