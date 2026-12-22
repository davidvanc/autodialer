package be.dhaeyer.autodialer

import android.content.Context
import android.content.res.AssetFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Wat het Rust-deel antwoordt: de toestand, wat er nu moet gebeuren, en een fout. */
class Reply(json: JSONObject) {
    val state: JSONObject = json.getJSONObject("state")
    val actions: List<JSONObject> = json.getJSONArray("actions").objects()
    val error: String? = json.text("error")
}

/**
 * Alle beslissingen vallen in Rust (src/app.rs). Dit geeft vragen door en laat het scherm
 * weten dat er iets veranderde. Alleen op de hoofdthread gebruiken.
 */
object Core {
    /** Het scherm, zolang het open is. */
    var listener: ((JSONObject) -> Unit)? = null

    fun send(context: Context, op: String, vararg values: Pair<String, Any>): Reply {
        val request = JSONObject(mapOf("op" to op, *values))
        val path = File(context.filesDir, "autodialer.json").path
        val answer = checkNotNull(Native.send(path, request.toString())) { "Geen antwoord op $op" }
        val reply = Reply(JSONObject(answer))
        if (op != "state") listener?.invoke(reply.state)
        return reply
    }

    /** Het ingesproken bericht dat in de app zit, of niets als deze versie er geen heeft. */
    fun message(context: Context): AssetFileDescriptor? =
        runCatching { context.assets.openFd("bericht.mp3") }.getOrNull()
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)
