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
        val body = JSONObject().apply {
            put("text", request.text)
            put("format", format)
            // "fish_default" 或空表示不指定 reference_id，使用官方默认声音。
            val referenceId = request.voiceId.takeIf {
                it.isNotBlank() && it != DEFAULT_VOICE.id
            }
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
            CloudTtsAudio(bytes, format, request.sampleRate)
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
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val FORMATS = setOf("mp3", "wav", "pcm", "opus")
        val DEFAULT_VOICE = CloudTtsVoiceDescriptor(
            id = "fish_default",
            displayName = "Fish Audio 默认声音",
            locale = "多语言",
        )
    }
}
