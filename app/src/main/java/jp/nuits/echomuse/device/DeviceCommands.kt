package jp.nuits.echomuse.device

import android.content.Context
import android.util.Log
import org.json.JSONObject

class OwnerChangedException : Exception("unpaired")

/**
 * Lets a running command check that the pairing which requested it is still the current owner.
 * Commands wait on HTTP or the UI, so call [ensureValid] right before every side effect, outside
 * blocks that catch [Exception].
 */
class CommandScope(private val ownerValid: () -> Boolean) {
    fun isValid(): Boolean = ownerValid()

    fun ensureValid() {
        if (!ownerValid()) throw OwnerChangedException()
    }
}

/** A group of Muse device commands (link.register `commands_v2` entries) that one feature owns. */
interface DeviceCommandModule {
    /** Markdown bullets appended to the device guide Muse reads through `device.guide`. */
    val guide: String

    /** Command name -> spec (`description`, `required`, `optional`, optional `timeout_ms`). */
    fun specs(): Map<String, JSONObject>

    /**
     * Runs [name]. Must return [DeviceResult.ok] or [DeviceResult.error]; never throws on bad input.
     */
    fun execute(ctx: Context, name: String, params: JSONObject, scope: CommandScope): JSONObject

    /** Called once per process and after boot, e.g. to reschedule alarms. */
    fun onAppStart(ctx: Context) {}
}

object DeviceCommands {
    private const val TAG = "EchoMuse"

    /** Feature modules. Order only affects the guide text. */
    private val modules: List<DeviceCommandModule> = listOf(
        CameraModule,
    )

    private val modulesByName: Map<String, DeviceCommandModule> = indexByName()

    private fun indexByName(): Map<String, DeviceCommandModule> {
        val index = LinkedHashMap<String, DeviceCommandModule>()
        for (module in modules) {
            for (name in module.specs().keys) {
                check(index.put(name, module) == null) { "Duplicate device command: $name" }
            }
        }
        return index
    }

    @Volatile
    private var started = false

    fun onAppStart(ctx: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        for (module in modules) {
            try {
                module.onAppStart(ctx.applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "Device module start failed", e)
            }
        }
    }

    fun specs(): Map<String, JSONObject> {
        val out = LinkedHashMap<String, JSONObject>()
        for (m in modules) out.putAll(m.specs())
        return out
    }

    fun guideMarkdown(): String =
        modules.map { it.guide.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    /** Returns null when no module owns [name], so the caller can report an unknown command. */
    fun execute(ctx: Context, name: String, params: JSONObject, scope: CommandScope): JSONObject? {
        val module = modulesByName[name] ?: return null
        return try {
            scope.ensureValid()
            module.execute(ctx, name, params, scope).also { scope.ensureValid() }
        } catch (_: OwnerChangedException) {
            DeviceResult.error("unpaired")
        } catch (e: Exception) {
            Log.w(TAG, "Device command $name failed", e)
            DeviceResult.error("internal_error", e.javaClass.simpleName)
        }
    }
}

/** Results in the shape MuseLink.handleInvoke expects: {ok, payload} or {ok:false, error}. */
object DeviceResult {
    fun ok(payload: JSONObject = JSONObject()): JSONObject =
        JSONObject().put("ok", true).put("payload", payload)

    fun error(code: String, message: String = ""): JSONObject =
        JSONObject().put("ok", false).put("error", if (message.isEmpty()) code else "$code: $message")
}

/** Builder for command specs in the muse-gadget-sdk `commands_v2` format. */
class SpecBuilder(private val description: String) {
    private val required = JSONObject()
    private val optional = JSONObject()
    private var timeoutMs: Int? = null

    fun required(name: String, type: String, description: String, extra: JSONObject.() -> Unit = {}) = apply {
        required.put(name, JSONObject().put("type", type).put("description", description).apply(extra))
    }

    fun optional(name: String, type: String, description: String, extra: JSONObject.() -> Unit = {}) = apply {
        optional.put(name, JSONObject().put("type", type).put("description", description).apply(extra))
    }

    fun timeout(ms: Int) = apply { timeoutMs = ms }

    fun build(): JSONObject = JSONObject()
        .put("description", description)
        .put("required", required)
        .put("optional", optional)
        .apply { timeoutMs?.let { put("timeout_ms", it) } }
}

fun spec(description: String, block: SpecBuilder.() -> Unit = {}): JSONObject =
    SpecBuilder(description).apply(block).build()
