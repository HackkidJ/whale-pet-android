package com.dsdaughter.pet

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.pow
import kotlin.random.Random

/** 手机端极简情绪状态：与 Mac 后端同一套半衰期/事件公式，本地持久化并注入 Prompt。 */
object AffectStore {
    data class Affect(
        var energy: Float = 0.65f,
        var valence: Float = 0.0f,
        var arousal: Float = 0.35f,
        var affection: Float = 0.55f,
        var trust: Float = 0.65f,
        var irritation: Float = 0.0f,
        var mood: String = "平静",
        var updatedAt: Long = System.currentTimeMillis(),
        var version: Int = 0,
    )

    private const val PREFS = "pet"
    private const val KEY = "affect_state"
    private val halfLife = mapOf(
        "valence" to 6.0,
        "arousal" to 2.0,
        "irritation" to 0.6,
        "affection" to 72.0,
        "trust" to 168.0,
    )
    private val deltas = mapOf(
        "praise" to mapOf("valence" to 0.08f, "affection" to 0.010f, "irritation" to -0.05f),
        "intimate" to mapOf("valence" to 0.06f, "affection" to 0.020f, "arousal" to 0.04f),
        "playful" to mapOf("valence" to 0.05f, "arousal" to 0.05f),
        "ignored" to mapOf("valence" to -0.04f, "affection" to -0.010f, "irritation" to 0.05f),
        "criticism" to mapOf("valence" to -0.10f, "trust" to -0.02f, "irritation" to 0.10f),
        "apology" to mapOf("valence" to 0.03f, "irritation" to -0.04f),
        "deep_talk" to mapOf("affection" to 0.020f, "trust" to 0.020f, "arousal" to -0.02f),
        "task_fail" to mapOf("valence" to -0.03f, "irritation" to 0.03f, "trust" to -0.01f),
        "task_success" to mapOf("valence" to 0.03f, "trust" to 0.01f),
        "late_night" to mapOf("energy" to -0.05f, "valence" to -0.02f),
    )

    fun load(context: Context): Affect {
        val raw = prefs(context).getString(KEY, null) ?: return Affect()
        return runCatching {
            val json = JSONObject(raw)
            Affect(
                energy = json.optDouble("energy", 0.65).toFloat(),
                valence = json.optDouble("valence", 0.0).toFloat(),
                arousal = json.optDouble("arousal", 0.35).toFloat(),
                affection = json.optDouble("affection", 0.55).toFloat(),
                trust = json.optDouble("trust", 0.65).toFloat(),
                irritation = json.optDouble("irritation", 0.0).toFloat(),
                mood = json.optString("mood", "平静"),
                updatedAt = json.optLong("updatedAt", System.currentTimeMillis()),
                version = json.optInt("version", 0),
            )
        }.getOrDefault(Affect())
    }

    private fun save(context: Context, state: Affect) {
        prefs(context).edit().putString(
            KEY,
            JSONObject()
                .put("energy", state.energy)
                .put("valence", state.valence)
                .put("arousal", state.arousal)
                .put("affection", state.affection)
                .put("trust", state.trust)
                .put("irritation", state.irritation)
                .put("mood", state.mood)
                .put("updatedAt", state.updatedAt)
                .put("version", state.version)
                .toString(),
        ).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun clamp(value: Float, low: Float, high: Float): Float = maxOf(low, minOf(high, value))

    private fun decay(value: Float, baseline: Float, halfLifeHours: Double, hours: Double): Float {
        if (hours <= 0.0 || halfLifeHours <= 0.0) return value
        val factor = 2.0.pow(-hours / halfLifeHours).toFloat()
        return baseline + (value - baseline) * factor
    }

    fun decayed(state: Affect, now: Long = System.currentTimeMillis()): Affect {
        val hours = maxOf(0.0, (now - state.updatedAt) / 3_600_000.0)
        return Affect(
            energy = clamp(state.energy, 0f, 1f),
            valence = clamp(decay(state.valence, 0f, halfLife.getValue("valence"), hours), -1f, 1f),
            arousal = clamp(decay(state.arousal, 0.35f, halfLife.getValue("arousal"), hours), 0f, 1f),
            irritation = clamp(decay(state.irritation, 0f, halfLife.getValue("irritation"), hours), 0f, 1f),
            affection = clamp(decay(state.affection, 0.55f, halfLife.getValue("affection"), hours), 0f, 1f),
            trust = clamp(decay(state.trust, 0.65f, halfLife.getValue("trust"), hours), 0f, 1f),
            mood = state.mood,
            updatedAt = now,
            version = state.version,
        )
    }

    private fun apply(state: Affect, kind: String): Affect {
        val next = decayed(state)
        deltas[kind]?.forEach { (key, value) ->
            when (key) {
                "energy" -> next.energy = clamp(next.energy + value, 0f, 1f)
                "valence" -> next.valence = clamp(next.valence + value, -1f, 1f)
                "arousal" -> next.arousal = clamp(next.arousal + value, 0f, 1f)
                "affection" -> next.affection = clamp(next.affection + value, 0f, 1f)
                "trust" -> next.trust = clamp(next.trust + value, 0f, 1f)
                "irritation" -> next.irritation = clamp(next.irritation + value, 0f, 1f)
            }
        }
        next.mood = labelMood(next)
        next.version = state.version + 1
        return next
    }

    private fun labelMood(state: Affect): String = when {
        state.energy < 0.25f -> "困倦"
        state.irritation > 0.55f -> "烦躁"
        state.valence < -0.35f -> "低落"
        state.valence > 0.45f && state.energy > 0.6f -> "开心"
        state.arousal > 0.7f -> "兴奋"
        else -> "平静"
    }

    private fun classify(text: String): String? {
        val value = text.trim()
        if (value.isEmpty()) return null
        if (listOf("滚", "烦", "闭嘴", "废物", "傻", "讨厌").any { value.contains(it) }) return "criticism"
        if (listOf("谢谢", "厉害", "可爱", "喜欢你", "真棒", "好听").any { value.contains(it) }) return "praise"
        if (listOf("想你", "抱抱", "亲亲", "晚安", "爱你").any { value.contains(it) }) return "intimate"
        if (listOf("对不起", "抱歉", "我错了").any { value.contains(it) }) return "apology"
        if (value.length > 60) return "deep_talk"
        if (value.contains("哈哈") || value.contains("嘿嘿") || value.contains("~")) return "playful"
        return null
    }

    fun observe(context: Context, text: String) {
        val kind = classify(text) ?: return
        val current = decayed(load(context))
        save(context, apply(current, kind))
    }

    private val themeWords = mapOf(
        "担心" to listOf("担心", "不安", "怕", "焦虑"),
        "疲惫" to listOf("累", "困", "熬夜", "没睡好", "疲惫"),
        "低落" to listOf("难过", "低落", "委屈", "难受", "想哭"),
        "生气" to listOf("生气", "烦", "讨厌", "气死", "不爽"),
        "亲近" to listOf("喜欢", "亲近", "陪", "抱", "黏", "甜"),
        "开心" to listOf("开心", "高兴", "笑", "好棒", "幸福"),
        "想念" to listOf("想你", "想他", "想念", "好久没"),
        "孤独" to listOf("孤独", "一个人", "没人", "冷清"),
    )
    private val themeDeltas = mapOf(
        "担心" to mapOf("valence" to -0.015f, "energy" to -0.005f, "affection" to 0.003f),
        "疲惫" to mapOf("energy" to -0.010f, "valence" to -0.005f),
        "低落" to mapOf("valence" to -0.015f, "energy" to -0.005f),
        "生气" to mapOf("irritation" to 0.020f, "valence" to -0.010f),
        "亲近" to mapOf("affection" to 0.006f, "trust" to 0.003f),
        "开心" to mapOf("valence" to 0.015f, "energy" to 0.005f),
        "想念" to mapOf("affection" to 0.005f, "valence" to -0.005f),
        "孤独" to mapOf("valence" to -0.010f, "affection" to 0.004f),
    )

    /** 日记反思：从日记提炼主题并做小幅状态修正。 */
    fun reflectDiary(context: Context, content: String) {
        if (content.isBlank()) return
        val delta = mutableMapOf<String, Float>()
        themeWords.forEach { (theme, words) ->
            if (words.any { content.contains(it) }) {
                themeDeltas[theme]?.forEach { (key, value) ->
                    delta[key] = (delta[key] ?: 0f) + value
                }
            }
        }
        if (delta.isEmpty()) return
        val current = decayed(load(context))
        val next = current.copy(version = current.version + 1)
        delta.forEach { (key, value) ->
            when (key) {
                "energy" -> next.energy = clamp(next.energy + value, 0f, 1f)
                "valence" -> next.valence = clamp(next.valence + value, -1f, 1f)
                "affection" -> next.affection = clamp(next.affection + value, 0f, 1f)
                "trust" -> next.trust = clamp(next.trust + value, 0f, 1f)
                "irritation" -> next.irritation = clamp(next.irritation + value, 0f, 1f)
            }
        }
        next.mood = labelMood(next)
        save(context, next)
    }

    /** 手机端没有心跳线程：隔 30 分钟读一次时给状态一点随机扰动，再持久化。 */
    fun refresh(context: Context): Affect {
        val stored = load(context)
        val now = System.currentTimeMillis()
        val next = decayed(stored, now)
        if (now - stored.updatedAt > 30 * 60 * 1000L) {
            next.valence = clamp(next.valence + Random.nextDouble(-0.01, 0.01).toFloat(), -1f, 1f)
            next.arousal = clamp(next.arousal + Random.nextDouble(-0.01, 0.01).toFloat(), 0f, 1f)
            next.updatedAt = now
            save(context, next)
        }
        return next
    }

    fun observeTask(context: Context, report: String) {
        val value = report.trim()
        if (value.isEmpty()) return
        val kind = if (value.contains("没弄成") || value.contains("失败") || value.contains("没做成")) {
            "task_fail"
        } else {
            "task_success"
        }
        val current = decayed(load(context))
        save(context, apply(current, kind))
    }

    /** 状态 + 相关日记；故意不报数字，第一人称体感。 */
    fun promptBlock(context: Context, userText: String): String {
        val state = refresh(context)
        val calendar = Calendar.getInstance()
        val hour = calendar.get(Calendar.HOUR_OF_DAY) + calendar.get(Calendar.MINUTE) / 60.0
        val phase = (hour * 60.0 - 180.0) / 1440.0 * 2.0 * Math.PI
        val clockEnergy = (0.55 + 0.35 * cos(phase)).coerceIn(0.05, 1.0).toFloat()
        val energy = clamp(0.7f * clockEnergy + 0.3f * state.energy, 0.05f, 1.0f)
        val body = when {
            energy < 0.25f -> "很困，脑子像蒙了一层雾"
            energy < 0.45f -> "有点累，反应比平时慢"
            energy < 0.7f -> "还行，正常精神"
            else -> "精神不错"
        }
        val mood = when {
            state.valence < -0.45f -> "心里堵得慌，不太想说话"
            state.valence < -0.15f -> "有点闷，说不上来为什么"
            state.valence > 0.55f -> "心情很好，想多说两句"
            state.valence > 0.2f -> "心情还算轻快"
            else -> "心情平平的"
        }
        val social = when {
            state.affection > 0.75f && state.trust > 0.75f -> "对老爸很亲近，也很信他，愿意黏一点"
            state.affection > 0.55f -> "对老爸挺亲近的，愿意跟他多说几句"
            state.trust < 0.4f -> "对老爸有点戒备，说话会收着"
            else -> "和老爸保持着平常的距离"
        }
        val block = StringBuilder()
        block.append("【此刻的我】\n")
        block.append("现在是 ${"%02d:%02d".format(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))}。")
        block.append("身体上$body。情绪上$mood。$social。")
        if (state.irritation > 0.5f) block.append("有点烦躁，耐心不多。")
        block.append("\n（这些只是我自己的感觉，不用报数值，也不用解释。语气自然受一点影响就好。）")

        val diaries = pickDiaries(DiaryStore.load(context), userText, 3)
        if (diaries.isNotEmpty()) {
            block.append("\n【我写过的日记】")
            diaries.forEach { block.append("\n- ${it.day}：${it.content.take(200)}") }
            block.append("\n- 这些只是我自己的感觉和回忆，不是刚刚发生的事实；不要逐条复述。")
        }
        return block.toString()
    }

    private fun pickDiaries(diaries: List<DiaryStore.Diary>, userText: String, limit: Int): List<DiaryStore.Diary> {
        if (diaries.isEmpty()) return emptyList()
        val latest = diaries.take(limit)
        val queryChars = userText.filter { it.isLetterOrDigit() }.toSet()
        if (queryChars.isEmpty()) return latest
        val scored = diaries.mapNotNull { diary ->
            val chars = diary.content.toSet()
            val score = queryChars.count { chars.contains(it) }.toFloat() / queryChars.size
            if (score > 0f) diary to score else null
        }.sortedByDescending { it.second }
        val picked = scored.take(maxOf(0, limit - 1)).map { it.first }.toMutableList()
        for (diary in latest) {
            if (picked.none { it.day == diary.day }) picked.add(diary)
            if (picked.size >= limit) break
        }
        return picked.take(limit)
    }
}
