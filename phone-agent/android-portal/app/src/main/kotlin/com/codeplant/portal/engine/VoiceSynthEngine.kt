package com.codeplant.portal.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * On-Device Voice Synthesis & Voice-Changer Engine + Optional External Voice-Clone TTS Gateway.
 * - Built-in 5 zero-cost presets (natural / warm / deep / bright / playful) via Android TextToSpeech.
 * - Optional Voice-Clone API (OpenAI-compatible /audio/speech, FishAudio, CosyVoice) to mimic the user's own voice.
 * - Supports instant audio preview AND file synthesis with exact duration for WeChat "按住 说话" recording.
 */
class VoiceSynthEngine(private val appContext: Context, private val cfg: SecureConfigStore) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activePlayer: MediaPlayer? = null

    private fun presetParams(preset: String): Pair<Float, Float> = when (preset.lowercase()) {
        "warm" -> 0.96f to 0.95f     // 温和职场
        "deep" -> 0.76f to 0.93f     // 沉稳低音
        "bright" -> 1.18f to 1.06f   // 清亮活力
        "playful" -> 1.36f to 1.12f  // 俏皮变声
        else -> 1.0f to 1.0f         // 自然原声
    }

    suspend fun synthesizeToAudioFile(text: String, presetOverride: String = ""): Pair<File, Long>? = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return@withContext null

        val outDir = File(appContext.cacheDir, "voice_synth").apply { mkdirs() }

        // 1) If user configured an external Voice-Clone TTS endpoint, try it first!
        val cloneUrl = cfg.voiceCloneUrl
        val cloneKey = cfg.voiceCloneKey
        if (cloneUrl.startsWith("http") && cloneKey.isNotBlank()) {
            val mp3File = File(outDir, "clone_${System.currentTimeMillis()}.mp3")
            val ok = synthesizeViaCloneApi(cloneUrl, cloneKey, cfg.voiceCloneVoiceId, cleanText, mp3File)
            if (ok && mp3File.exists() && mp3File.length() > 800) {
                val dur = measureDurationMs(mp3File) ?: (cleanText.length * 240L).coerceIn(1_800L, 45_000L)
                return@withContext mp3File to dur
            }
        }

        // 2) Fallback: Android Native TextToSpeech with Voice-Changer Pitch & Speed Presets
        val wavFile = File(outDir, "tts_${System.currentTimeMillis()}.wav")
        val preset = presetOverride.ifBlank { cfg.voicePreset }
        val (pitch, rate) = presetParams(preset)

        val ready = CompletableDeferred<Boolean>()
        var tts: TextToSpeech? = null
        tts = TextToSpeech(appContext) { status ->
            ready.complete(status == TextToSpeech.SUCCESS)
        }
        val initOk = withTimeoutOrNull(5_000L) { ready.await() } ?: false
        if (!initOk) {
            runCatching { tts.shutdown() }
            return@withContext null
        }

        val done = CompletableDeferred<Boolean>()
        val uttId = "cp_${UUID.randomUUID()}"
        tts.language = Locale.SIMPLIFIED_CHINESE
        tts.setPitch(pitch)
        tts.setSpeechRate(rate)
        tts.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uttId) done.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uttId) done.complete(false)
                }
            },
        )
        val synthOk = tts.synthesizeToFile(cleanText, Bundle(), wavFile, uttId) == TextToSpeech.SUCCESS
        val finished = if (synthOk) (withTimeoutOrNull(18_000L) { done.await() } ?: false) else false
        runCatching { tts.shutdown() }

        if (!finished || !wavFile.exists() || wavFile.length() < 512) return@withContext null
        val dur = measureDurationMs(wavFile) ?: (cleanText.length * 230L).coerceIn(1_500L, 45_000L)
        wavFile to dur
    }

    private fun synthesizeViaCloneApi(url: String, key: String, voiceId: String, text: String, dest: File): Boolean = runCatching {
        val payload = JSONObject().apply {
            put("model", "tts-1")
            put("input", text)
            put("voice", voiceId.ifBlank { "alloy" })
            put("response_format", "mp3")
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use false
            val bytes = resp.body?.bytes() ?: return@use false
            dest.writeBytes(bytes)
            bytes.size > 800
        }
    }.getOrDefault(false)

    private fun measureDurationMs(file: File): Long? = runCatching {
        val mp = MediaPlayer()
        mp.setDataSource(file.absolutePath)
        mp.prepare()
        val d = mp.duration.toLong()
        mp.release()
        d.takeIf { it > 300L }
    }.getOrNull()

    fun playAudioFileAsync(file: File) {
        stopPlayback()
        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener { runCatching { it.release() } }
                prepare()
                start()
            }
            activePlayer = mp
        }
    }

    fun stopPlayback() {
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        activePlayer = null
    }

    suspend fun previewVoice(text: String, preset: String = ""): JSONObject {
        val res = synthesizeToAudioFile(text, preset)
            ?: return JSONObject().put("ok", false).put("error", "语音合成失败，请确认手机系统已安装中文 TTS 语音引擎或配置语音克隆接口。")
        playAudioFileAsync(res.first)
        return JSONObject()
            .put("ok", true)
            .put("durationMs", res.second)
            .put("preset", preset.ifBlank { cfg.voicePreset })
            .put("message", "🔊 正在试听语音（时长 ${(res.second / 1000.0).let { String.format(Locale.US, "%.1f", it) }}s，声线：${preset.ifBlank { cfg.voicePreset }}）")
    }
}
