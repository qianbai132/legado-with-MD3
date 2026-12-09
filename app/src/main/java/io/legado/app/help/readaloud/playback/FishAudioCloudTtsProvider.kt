package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Fish Audio 云 TTS。
 *
 * - 合成：POST {baseUrl}/v1/tts，鉴权 `Authorization: Bearer <apiKey>`，
 *   模型通过 **请求头 `model`** 指定（默认 s3-pro-free，即 S3 Pro Free），返回二进制音频。
 * - 音色：Fish Audio 的“音色”即账号下的声音模型（reference_id）。连接测试时
 *   通过 GET {baseUrl}/model?self=true 拉取用户自己的克隆音色；拉取失败时
 *   回退到内置“默认声音”（不传 reference_id，由官方默认音色合成），保证
 *   没有克隆音色也能完成连接测试与朗读。
 * - 音色稳定性：Fish Audio 的 temperature/top_p 默认均为 0.7，随机性高。听书是
 *   把正文切成一句一句、逐句独立请求合成的，高随机性会让同一音色在句子之间
 *   漂移（表现为“一直变声”）。这里显式压低采样随机性来锁定音色，并允许在引擎
 *   的可选参数(optionsJson)里覆盖微调：{"temperature":0.2,"top_p":0.2}。
 */
internal class FishAudioCloudTtsProvider : CloudTtsProvider {
    override val type = CloudTtsProviderType.FishAudio

    override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        val remote = runCatching { fetchRemoteModels(engine) }.getOrElse { emptyList() }
        return buildList {
            add(DEFAULT_VOICE)
            addAll(remote)
        }
    }

    override fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        require(request.text.isNotBlank()) { "朗读文本不能为空" }
        val format = request.format.lowercase().let { if (it in FORMATS) it else "mp3" }
        val model = engine.model.ifBlank { DEFAULT_MODEL }
        // 压低生成随机性：听书逐句独立合成，temperature/top_p 过高会让音色在
        // 句与句之间漂移。默认取稳定值，可在引擎可选参数里覆盖微调。
        val options = runCatching { JSONObject(engine.optionsJson) }.getOrElse { JSONObject() }
        val temperature = options.optDouble("temperature", DEFAULT_TEMPERATURE)
            .coerceIn(0.0, 1.0)
        val topP = options.optDouble("top_p", DEFAULT_TOP_P).coerceIn(0.0, 1.0)
        val body = JSONObject().apply {
            put("text", request.text)
            put("format", format)
            // 锁定音色：降低随机采样，避免逐句合成时音色漂移（"变声"）。
            put("temperature", temperature)
            put("top_p", topP)
            // 音色锚点：优先用选中的具体音色；否则用引擎可选参数里配置的固定
            // reference_id 彻底锁死音色；都没有才不传（官方默认声音）。
            // 听书逐句独立请求，固定的 reference_id 是消除"变声"的根本手段。
            val referenceId = request.voiceId.takeIf {
                it.isNotBlank() && it != DEFAULT_VOICE.id
            } ?: options.optString("reference_id", "").takeIf { it.isNotBlank() }
            if (referenceId != null) put("reference_id", referenceId)
            val prosody = JSONObject()
            if (request.speed.isFinite() && request.speed != 1f) {
                prosody.put("speed", request.speed.coerceIn(0.5f, 2.0f))
            }
            // Fish Audio 的 volume 单位是 dB（默认 0），这里把倍率换算成 dB。
            if (request.volume.isFinite() && request.volume > 0f && request.volume != 1f) {
                val db = (20 * kotlin.math.log10(request.volume.toDouble()))
                    .coerceIn(-30.0, 30.0)
                prosody.put("volume", db)
            }
            if (prosody.length() > 0) put("prosody", prosody)
            request.sampleRate?.takeIf { it > 0 }?.let { put("sample_rate", it) }
        }
        val baseUrl = engine.baseUrl.ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
        val httpRequest = Request.Builder()
            .url("$baseUrl/v1/tts")
            .header("Authorization", "Bearer ${engine.apiKey}")
            .header("Content-Type", "application/json")
            // Fish Audio 把模型放在请求头，而非 body。
            .header("model", model)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return cloudTtsHttpClient.newCall(httpRequest).execute().use { response ->
            val bytes = response.requireCloudTtsSuccessful("Fish Audio").body.bytes()
            require(bytes.isNotEmpty()) { "Fish Audio 没有返回音频数据" }
            if (format == "pcm") {
                // Fish Audio 的 pcm 是无头 16bit 裸流，Android MediaPlayer 无法直接播放。
                // 补 44 字节 WAV 头后再交给播放器，避免"试听播放失败/无声"。
                val rate = request.sampleRate?.takeIf { it > 0 } ?: DEFAULT_PCM_SAMPLE_RATE
                CloudTtsAudio(pcm16MonoToWav(bytes, rate), "wav", rate)
            } else {
                CloudTtsAudio(bytes, format, request.sampleRate)
            }
        }
    }

    private fun fetchRemoteModels(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> {
        val baseUrl = engine.baseUrl.ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
        val httpRequest = Request.Builder()
            .url("$baseUrl/model?self=true&page_size=100")
            .header("Authorization", "Bearer ${engine.apiKey}")
            .get()
            .build()
        return cloudTtsHttpClient.newCall(httpRequest).execute().use { response ->
            val json = JSONObject(response.requireCloudTtsSuccessful("Fish Audio 音色列表").body.string())
            val items = json.optJSONArray("items") ?: return emptyList()
            buildList {
                for (index in 0 until items.length()) {
                    val model = items.optJSONObject(index) ?: continue
                    val id = model.optString("_id").ifBlank { model.optString("id") }
                    if (id.isBlank()) continue
                    val title = model.optString("title").ifBlank { id }
                    val languages = model.optJSONArray("languages")
                    val locale = if (languages != null && languages.length() > 0) {
                        languages.optString(0)
                    } else ""
                    add(CloudTtsVoiceDescriptor(id = id, displayName = title, locale = locale))
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_BASE_URL = "https://api.fish.audio"
        const val DEFAULT_MODEL = "s3-pro-free"
        // pcm 裸流补 WAV 头时使用的默认采样率（请求未指定 sample_rate 时）
        const val DEFAULT_PCM_SAMPLE_RATE = 24_000
        // 低随机性以锁定音色：Fish Audio 官方默认 0.7/0.7，逐句合成会明显变声。
        const val DEFAULT_TEMPERATURE = 0.2
        const val DEFAULT_TOP_P = 0.2
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val FORMATS = setOf("mp3", "wav", "pcm", "opus")
        val DEFAULT_VOICE = CloudTtsVoiceDescriptor(
            id = "fish_default",
            displayName = "Fish Audio 默认声音",
            locale = "多语言",
        )
    }
}
