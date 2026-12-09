package com.dsdaughter.pet

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.nio.LongBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地 ONNX 句向量：Xenova/paraphrase-multilingual-MiniLM-L12-v2 quantized。
 * tokenizer 使用资源里的词表；模型不可用时由 LocalMemoryStore 回退到 n-gram 向量。
 */
object OnnxEmbedding {
    private const val MODEL = "onnx/model_quantized.onnx"
    private const val TOKENIZER = "onnx/tokenizer.json"
    private const val MAX_LEN = 128
    private const val DIM = 384
    private var context: Context? = null
    private var session: OrtSession? = null
    private var env: OrtEnvironment? = null
    private var vocab: Map<String, Long> = emptyMap()
    private var unkId = 3L
    private var clsId = 0L
    private var sepId = 2L
    private val failed = AtomicBoolean(false)

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    fun available(): Boolean = session != null || (!failed.get() && context != null)

    fun backend(context: Context): String {
        init(context)
        ensure()
        return if (session != null) "onnx" else "hash-fallback"
    }

    private fun ensure() {
        if (session != null || failed.get()) return
        val c = context ?: return
        try {
            val model = c.assets.open(MODEL).use { it.readBytes() }
            val tokenizer = c.assets.open(TOKENIZER).bufferedReader().use { JSONObject(it.readText()) }
            val modelObj = tokenizer.optJSONObject("model")
            val vocabObj = modelObj?.optJSONObject("vocab") ?: JSONObject()
            vocab = buildMap {
                val keys = vocabObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, vocabObj.optLong(key))
                }
            }
            unkId = vocab["<unk>"] ?: vocab["<UNK>"] ?: 3L
            clsId = vocab["<s>"] ?: 0L
            sepId = vocab["</s>"] ?: 2L
            env = OrtEnvironment.getEnvironment()
            session = env!!.createSession(model)
        } catch (_: Throwable) {
            failed.set(true)
        }
    }

    /** 返回 L2 归一化句向量；中文按字/词表 piece 处理，模型不可用返回 null。 */
    fun embed(text: String): FloatArray? {
        ensure()
        val s = session ?: return null
        val e = env ?: return null
        val ids = tokenize(text)
        val input = LongArray(MAX_LEN) { 1L }
        val mask = LongArray(MAX_LEN)
        ids.take(MAX_LEN).forEachIndexed { i, id -> input[i] = id; mask[i] = 1L }
        val inputTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(input), longArrayOf(1, MAX_LEN.toLong()))
        val maskTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), longArrayOf(1, MAX_LEN.toLong()))
        try {
            val names = s.inputNames
            val inputs = mutableMapOf<String, OnnxTensor>()
            inputs[names.firstOrNull { it.contains("input_ids") } ?: names.first()] = inputTensor
            names.firstOrNull { it.contains("attention") }?.let { inputs[it] = maskTensor }
            s.run(inputs).use { result ->
                val raw = result[0].value
                val vector = when (raw) {
                    is Array<*> -> {
                        val batch = raw[0]
                        when (batch) {
                            is FloatArray -> batch
                            is Array<*> -> meanPool(batch, mask)
                            else -> null
                        }
                    }
                    is Array<*> -> null
                    else -> null
                } ?: return null
                val out = FloatArray(minOf(DIM, vector.size)) { vector[it] }
                val norm = kotlin.math.sqrt(out.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
                for (i in out.indices) out[i] /= norm
                return out
            }
        } catch (_: Throwable) {
            return null
        } finally {
            inputTensor.close()
            maskTensor.close()
        }
    }

    private fun meanPool(batch: Array<*>, mask: LongArray): FloatArray? {
        val first = batch.firstOrNull() as? FloatArray ?: return null
        val output = FloatArray(first.size)
        var count = 0f
        batch.forEachIndexed { i, row ->
            val values = row as? FloatArray ?: return@forEachIndexed
            if (i < mask.size && mask[i] == 1L) {
                for (j in values.indices) output[j] += values[j]
                count += 1f
            }
        }
        if (count == 0f) return null
        for (i in output.indices) output[i] /= count
        return output
    }

    private fun tokenize(text: String): List<Long> {
        val output = mutableListOf(clsId)
        text.trim().take(300).forEach { ch ->
            if (ch.isWhitespace()) return@forEach
            val candidates = listOf("▁$ch", ch.toString(), " $ch")
            output += candidates.firstNotNullOfOrNull { vocab[it] } ?: unkId
            if (output.size >= MAX_LEN - 1) return@forEach
        }
        output += sepId
        return output
    }
}
