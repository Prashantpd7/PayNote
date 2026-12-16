package dev.quickupi

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A replaceable, source-scoped snapshot; never payment confirmation or sync authorization. */
internal class NotionHistoryCache(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.filesDir, "notion-history.json"))

    fun read(source: String): JSONObject? = synchronized(lock) { runCatching {
        file.openRead().bufferedReader().use { JSONObject(it.readText()) }
            .takeIf { source.isNotBlank() && it.optString("source") == source }
    }.getOrNull() }

    fun write(source: String, rows: List<JSONObject>, savedAt: Long = System.currentTimeMillis()) = synchronized(lock) {
        val snapshot = JSONObject().put("source", source).put("savedAt", savedAt)
            .put("rows", JSONArray(rows))
        val output = file.startWrite()
        try {
            output.write(snapshot.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    fun remove(source: String, pageId: String) = synchronized(lock) {
        val snapshot = read(source) ?: return@synchronized
        write(source, snapshot.getJSONArray("rows").objects().filter { it.optString("id") != pageId }, snapshot.optLong("savedAt"))
    }

    fun clear() = synchronized(lock) { file.delete() }

    private companion object { val lock = Any() }
}
