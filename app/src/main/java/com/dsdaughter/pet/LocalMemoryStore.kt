package com.dsdaughter.pet

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.sqrt

/** 手机本地长期记忆：JSON 持久化 + 轻量中文字符 n-gram 语义索引。
 * 生成仍由 DeepSeek API 完成，记忆库和召回不依赖电脑/服务器。
 */
object LocalMemoryStore {
    data class Memory(val id: Long, val kind: String, val content: String, val importance: Float, val createdAt: Long, val vector: FloatArray)
    data class Relation(val key: String, val value: String, val updatedAt: Long)
    private const val PREFS = "pet"
    private const val KEY = "local_memory_v1"
    private const val DIM = 256
    private const val MAX_MEMORIES = 5000
    private const val MAX_EPISODES = 730

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun root(c: Context): JSONObject = runCatching { JSONObject(prefs(c).getString(KEY, "{}")) }.getOrDefault(JSONObject())
    private fun save(c: Context, root: JSONObject) = prefs(c).edit().putString(KEY, root.toString()).apply()

    /** 确定性轻量向量：中文字符/二元组哈希，避免手机加载大模型；可替换为 ONNX embedding。 */
    fun embed(text: String): FloatArray {
        OnnxEmbedding.embed(text)?.let { return it }
        val values = FloatArray(DIM)
        val chars = text.filter { !it.isWhitespace() }.toCharArray()
        fun add(token: String, weight: Float) {
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
            val index = ((digest[0].toInt() and 0xff) shl 8 or (digest[1].toInt() and 0xff)) % DIM
            values[index] += weight * if ((digest[2].toInt() and 1) == 0) 1f else -1f
        }
        chars.forEach { add(it.toString(), 1f) }
        for (i in 0 until chars.size - 1) add("${chars[i]}${chars[i + 1]}", 1.7f)
        val norm = sqrt(values.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(DIM) { values[it] / norm }
    }

    private fun encode(vector: FloatArray): String {
        val bytes = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        vector.forEach { bytes.putFloat(it) }
        return Base64.encodeToString(bytes.array(), Base64.NO_WRAP)
    }
    private fun decode(encoded: String): FloatArray {
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(DIM) { if (buffer.remaining() >= 4) buffer.float else 0f }
    }

    fun memories(context: Context): List<Memory> {
        val array = root(context).optJSONArray("memories") ?: return emptyList()
        return (0 until array.length()).mapNotNull { i -> runCatching {
            val x = array.getJSONObject(i)
            Memory(x.optLong("id"), x.optString("kind", "fact"), x.optString("content"), x.optDouble("importance", .5).toFloat(), x.optLong("createdAt"), decode(x.optString("vector")))
        }.getOrNull() }
    }

    fun addMemory(context: Context, kind: String, content: String, importance: Float = .5f) {
        val text = content.trim().take(500)
        if (text.isBlank()) return
        val current = memories(context).toMutableList()
        val vector = embed(text)
        val duplicate = current.firstOrNull { cosine(it.vector, vector) >= .90f }
        val now = System.currentTimeMillis()
        if (duplicate != null) return
        current.add(Memory(now, kind, text, importance.coerceIn(0f, 1f), now, vector))
        val array = JSONArray()
        current.sortedByDescending { it.createdAt }.take(MAX_MEMORIES).forEach {
            array.put(JSONObject().put("id", it.id).put("kind", it.kind).put("content", it.content).put("importance", it.importance).put("createdAt", it.createdAt).put("vector", encode(it.vector)))
        }
        val r = root(context).put("memories", array)
        save(context, r)
    }

    fun upsertRelation(context: Context, key: String, value: String) {
        val r = root(context); val relations = r.optJSONArray("relations") ?: JSONArray()
        val out = JSONArray(); var found = false
        for (i in 0 until relations.length()) {
            val x = relations.getJSONObject(i)
            if (x.optString("key") == key) { out.put(JSONObject().put("key", key).put("value", value.take(300)).put("updatedAt", System.currentTimeMillis())); found = true } else out.put(x)
        }
        if (!found) out.put(JSONObject().put("key", key).put("value", value.take(300)).put("updatedAt", System.currentTimeMillis()))
        save(context, r.put("relations", out))
    }

    fun addEpisode(context: Context, summary: String) {
        val r = root(context); val a = r.optJSONArray("episodes") ?: JSONArray(); val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date())
        val out = JSONArray(); var replaced = false
        for (i in 0 until a.length()) { val x=a.getJSONObject(i); if(x.optString("day")==day){out.put(JSONObject().put("day",day).put("summary",summary.take(500)).put("createdAt",System.currentTimeMillis()));replaced=true}else out.put(x) }
        if(!replaced) out.put(JSONObject().put("day",day).put("summary",summary.take(500)).put("createdAt",System.currentTimeMillis()))
        val trimmed=JSONArray(); for(i in 0 until minOf(out.length(), MAX_EPISODES)) trimmed.put(out.get(out.length() - 1 - i)); save(context,r.put("episodes",trimmed))
    }

    fun recall(context: Context, query: String, limit: Int = 6): List<Memory> {
        val q = embed(query)
        return memories(context).map { it to (cosine(q, it.vector) * .75f + it.importance * .15f + freshness(it.createdAt) * .10f) }.sortedByDescending { it.second }.take(limit).map { it.first }
    }
    private fun freshness(ts: Long): Float = (1f / (1f + ((System.currentTimeMillis()-ts).coerceAtLeast(0)/86_400_000f/180f)))
    private fun cosine(a: FloatArray,b: FloatArray): Float { var s=0f; for(i in 0 until minOf(a.size,b.size)) s+=a[i]*b[i]; return s }

    fun promptBlock(context: Context, query: String): String {
        val r = root(context); val lines = mutableListOf<String>()
        val relations = r.optJSONArray("relations") ?: JSONArray(); for(i in 0 until relations.length()){val x=relations.getJSONObject(i);lines += "- ${x.optString("key")}：${x.optString("value")}"}
        val recalled = recall(context, query)
        if (relations.length()>0) lines.add(0, "【关于老爸的长期画像】")
        if (recalled.isNotEmpty()) { lines += "【与这句话相关的记忆】"; recalled.forEach { lines += "- ${it.content}" } }
        val episodes = r.optJSONArray("episodes") ?: JSONArray(); if(episodes.length()>0) { lines += "【最近每日摘要】"; for(i in maxOf(0,episodes.length()-3) until episodes.length()) lines += "- ${episodes.getJSONObject(i).optString("summary")}" }
        return lines.joinToString("\n")
    }

    suspend fun extractAndSave(context: Context, user: String, assistant: String) = withContext(Dispatchers.IO) {
        val recent = ChatRepo.allMessages(context).takeLast(10).joinToString("\n") { "${if(it.fromUser) "老爸" else "鲸鲸"}：${it.text.take(300)}" }
        val raw = runCatching { DeepSeekClient.extractMemoryJson(context, recent) }.getOrNull() ?: return@withContext
        runCatching {
            val obj = JSONObject(raw.substring(raw.indexOf('{').coerceAtLeast(0), raw.lastIndexOf('}')+1))
            val ms=obj.optJSONArray("memories") ?: JSONArray(); for(i in 0 until ms.length()){val x=ms.getJSONObject(i); addMemory(context,x.optString("kind","fact"),x.optString("content"),x.optDouble("importance",.5).toFloat())}
            val rs=obj.optJSONArray("relations") ?: JSONArray(); for(i in 0 until rs.length()){val x=rs.getJSONObject(i);upsertRelation(context,x.optString("key"),x.optString("value"))}
            obj.optString("episode").takeIf { it.isNotBlank() }?.let { addEpisode(context,it) }
        }
    }
}
