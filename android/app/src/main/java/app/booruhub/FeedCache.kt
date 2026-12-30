package app.booruhub

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Stores a snapshot of the first page for display while the feed refreshes. */
internal class FeedCache(private val file: File) {
    private val writes = Dispatchers.IO.limitedParallelism(1)

    suspend fun write(key: String, posts: List<Post>) = withContext(writes) {
        if (posts.isEmpty()) {
            file.delete()
            return@withContext
        }
        runCatching {
            val entries = JSONArray()
            for (post in posts) entries.put(post.toJson().put("blocked", post.blocked))
            val temporary = File(file.path + ".tmp")
            temporary.writeText(JSONObject().put("key", key).put("posts", entries).toString())
            temporary.renameTo(file)
        }
        Unit
    }

    fun read(key: String): List<Post> {
        val record = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return emptyList()
        if (record.optString("key") != key) return emptyList()
        val entries = record.optJSONArray("posts") ?: return emptyList()
        return (0 until entries.length()).mapNotNull {
            runCatching { postFromJson(entries.getJSONObject(it)) }.getOrNull()
        }
    }
}
