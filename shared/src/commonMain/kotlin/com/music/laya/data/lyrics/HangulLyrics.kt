package com.music.laya.data.lyrics

import com.music.laya.data.lyrics.HangulPronunciation.Language
import com.music.laya.platform.HttpException
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import com.music.laya.platform.sha256
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okio.FileSystem
import okio.GzipSink
import okio.GzipSource
import okio.Path
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile

/**
 * The romanization button's Hangul mode: Japanese and Chinese lines spelled
 * in Hangul as they are sung, English and Korean lines left as they are.
 *
 * Two ways to make it, tried in the order the listener chose:
 *  - [Method.Rule] respells the Latin romanization [LyricsTranslation.romanize]
 *    already fetches ([HangulPronunciation]). Free, no key.
 *  - [Method.Gemini] asks the Gemini API with the listener's own key, which
 *    reads kanji in context and copes with mixed lines better.
 * When the first fails, the second is tried.
 *
 * What comes out is kept on the device, in [storeDir], per track and per lyric
 * sheet, so a song is made once and read back every time it plays. Unlike the
 * translation cache it is not in a cache directory the system may empty: it
 * goes only when the listener clears it ([clear]) or remakes a song
 * (`regenerate`).
 */
object HangulLyrics {

    enum class Method { Rule, Gemini }

    /** Why Gemini did not write a pronunciation it was asked for. */
    enum class GeminiProblem { NoKey, Quota, KeyRejected, Blocked, Failed }

    /**
     * How a pronunciation was made. [geminiProblem] is set when Gemini came
     * first but [Method.Rule] answered instead — a stand-in worth remaking.
     */
    data class Note(val method: Method, val geminiProblem: GeminiProblem?, val fromStore: Boolean)

    sealed interface Result {
        data class Ready(val lines: List<LyricLine>, val note: Note) : Result

        /** No Japanese or Chinese, and nothing but Hangul and Latin letters: already readable. */
        data object AlreadyReadable : Result

        /** No Japanese or Chinese, but another script, which the Latin romanization serves. */
        data object NotApplicable : Result

        data class Unavailable(val geminiProblem: GeminiProblem?) : Result
    }

    enum class KeyCheck { Ok, Rejected, Quota, Failed }

    data class Usage(val songs: Int, val bytes: Long)

    /** Where pronunciations are kept between runs; null keeps nothing. */
    @Volatile
    var storeDir: Path? = null

    // The -latest alias follows Google's current Flash model, so a retired
    // model version never breaks this.
    private const val MODEL = "gemini-flash-latest"
    private const val MODEL_URL = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL"
    private const val MAX_LINES_PER_REQUEST = 120
    private const val STORE_VERSION = 1

    private val json = Json { ignoreUnknownKeys = true }
    private val storeMutex = Mutex()
    private val fs get() = FileSystem.SYSTEM

    @Serializable
    private data class Saved(
        val version: Int = STORE_VERSION,
        val method: Method,
        val geminiProblem: GeminiProblem? = null,
        val texts: List<String>,
    )

    /**
     * The Hangul pronunciation of [lines]: the saved one if there is one (and
     * [regenerate] is false), otherwise newly made and saved.
     */
    suspend fun pronounce(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
        geminiFirst: Boolean,
        geminiKey: String,
        regenerate: Boolean,
    ): Result {
        val slots = LyricsTranslation.flatten(lines)
        if (slots.isEmpty()) return Result.Unavailable(null)
        val wanted = slots.indices.filter { HangulPronunciation.needsHangul(slots[it].text) }
        if (wanted.isEmpty()) {
            return if (slots.any { HangulPronunciation.hasOtherScript(it.text) }) {
                Result.NotApplicable
            } else {
                Result.AlreadyReadable
            }
        }

        val key = storeKey(trackId, slots)
        if (regenerate) {
            delete(key)
        } else {
            read(key)?.takeIf { it.texts.size == slots.size }?.let { saved ->
                return Result.Ready(
                    LyricsTranslation.rebuild(lines, slots, saved.texts),
                    Note(saved.method, saved.geminiProblem, fromStore = true),
                )
            }
        }

        val order = if (geminiFirst) listOf(Method.Gemini, Method.Rule) else listOf(Method.Rule, Method.Gemini)
        var problem: GeminiProblem? = null
        for (method in order) {
            val texts = when (method) {
                Method.Rule -> byRule(trackId, lines, slots, targetLanguageTag)
                Method.Gemini -> when (val answer = byGemini(geminiKey, slots, wanted)) {
                    is GeminiAnswer.Texts -> answer.texts
                    is GeminiAnswer.Problem -> {
                        problem = answer.problem
                        null
                    }
                }
            } ?: continue
            val standIn = problem.takeIf { method == Method.Rule && geminiFirst }
            write(key, Saved(method = method, geminiProblem = standIn, texts = texts))
            return Result.Ready(
                LyricsTranslation.rebuild(lines, slots, texts),
                Note(method, standIn, fromStore = false),
            )
        }
        return Result.Unavailable(problem)
    }

    /** The saved pronunciation of [lines], without making one. */
    suspend fun saved(trackId: String, lines: List<LyricLine>): Result.Ready? {
        val slots = LyricsTranslation.flatten(lines)
        if (slots.none { HangulPronunciation.needsHangul(it.text) }) return null
        val saved = read(storeKey(trackId, slots))?.takeIf { it.texts.size == slots.size } ?: return null
        return Result.Ready(
            LyricsTranslation.rebuild(lines, slots, saved.texts),
            Note(saved.method, saved.geminiProblem, fromStore = true),
        )
    }

    // ------------------------------------------------------------------ rule

    private suspend fun byRule(
        trackId: String,
        lines: List<LyricLine>,
        slots: List<LyricsTranslation.TextSlot>,
        targetLanguageTag: String,
    ): List<String>? {
        val latin = LyricsTranslation.romanize(trackId, lines, targetLanguageTag)
            as? LyricsTranslation.RomanizationResult.Romanized ?: return null
        val romanized = LyricsTranslation.flatten(latin.lines)
        if (romanized.size != slots.size) return null
        val songLanguage = HangulPronunciation.languageOf(latin.sourceLanguage)
        return slots.mapIndexed { index, slot ->
            val original = slot.text
            when {
                HangulPronunciation.needsHangul(original) -> {
                    // Kana settles it; a line of Han characters alone goes by the song.
                    val language = if (HangulPronunciation.hasKana(original)) {
                        Language.Japanese
                    } else {
                        songLanguage ?: Language.Japanese
                    }
                    HangulPronunciation.fromRomanized(original, romanized[index].text, language)
                }
                HangulPronunciation.hasOtherScript(original) -> romanized[index].text
                else -> original
            }
        }
    }

    // ---------------------------------------------------------------- gemini

    private sealed interface GeminiAnswer {
        data class Texts(val texts: List<String>) : GeminiAnswer
        data class Problem(val problem: GeminiProblem) : GeminiAnswer
    }

    private suspend fun byGemini(
        key: String,
        slots: List<LyricsTranslation.TextSlot>,
        wanted: List<Int>,
    ): GeminiAnswer {
        if (key.isBlank()) return GeminiAnswer.Problem(GeminiProblem.NoKey)
        val texts = slots.map { it.text }.toMutableList()
        for (chunk in wanted.chunked(MAX_LINES_PER_REQUEST)) {
            when (val answer = askGemini(key.trim(), chunk.map { slots[it].text })) {
                is GeminiAnswer.Texts -> chunk.forEachIndexed { n, index -> texts[index] = answer.texts[n] }
                is GeminiAnswer.Problem -> return answer
            }
        }
        return GeminiAnswer.Texts(texts)
    }

    private val INSTRUCTIONS = """
        You write Hangul pronunciation guides for song lyrics, so that Korean readers can sing along.
        The input is a JSON array of lyric lines. Return a JSON array with exactly one string per input line, in the same order: the line with every Japanese or Chinese word written in Hangul as it is sung.
        - Read kanji and hanzi as they are sung in this song. Never translate.
        - Leave English words, Korean, numbers and punctuation exactly as they are. Put spaces between words.
        - Japanese: k, t and p rows aspirated (카, 타, 파). つ 츠, す 스, ず/づ 즈, ち 치, し 시, じ/ぢ 지, じゃ じゅ じょ 쟈 쥬 죠, ちゃ ちゅ ちょ 챠 츄 쵸, ふ 후, を 오, the particles は 와 and へ 에. ん is a ㄴ final (신지테), っ is a ㅅ final (킷토). Write a long vowel out a second time (とうきょう 토오쿄오, ラーメン 라아멘).
        - Chinese: the usual Korean transcription of Mandarin (你好 니하오, 朋友 펑유).
        Example input: ["君の名前を呼んでる", "I love you ずっと"]
        Example output: ["키미노 나마에오 욘데루", "I love you 즛토"]
    """.trimIndent()

    private suspend fun askGemini(key: String, lines: List<String>): GeminiAnswer {
        val body = buildJsonObject {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", INSTRUCTIONS) }) }
            }
            putJsonArray("contents") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", json.encodeToString(lines)) })
                        }
                    },
                )
            }
            putJsonObject("generationConfig") {
                put("responseMimeType", "application/json")
                putJsonObject("responseSchema") {
                    put("type", "ARRAY")
                    putJsonObject("items") { put("type", "STRING") }
                }
            }
        }
        val response = call(
            HttpRequest(
                url = "$MODEL_URL:generateContent",
                method = "POST",
                headers = mapOf("x-goog-api-key" to key, "Accept" to "application/json"),
                body = body.toString().encodeToByteArray(),
                contentType = "application/json",
                callTimeoutMs = 90_000,
                connectTimeoutMs = 10_000,
            ),
        ) ?: return GeminiAnswer.Problem(GeminiProblem.Failed)
        problemOf(response)?.let { return GeminiAnswer.Problem(it) }

        val texts = runCatching {
            val root = json.parseToJsonElement(response.text()) as JsonObject
            if ((root["promptFeedback"] as? JsonObject)?.get("blockReason") != null) {
                return GeminiAnswer.Problem(GeminiProblem.Blocked)
            }
            val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: return GeminiAnswer.Problem(GeminiProblem.Blocked)
            val finish = (candidate["finishReason"] as? JsonPrimitive)?.contentOrNull
            if (finish != null && finish != "STOP" && finish != "MAX_TOKENS") {
                // SAFETY, RECITATION, BLOCKLIST, PROHIBITED_CONTENT, …
                return GeminiAnswer.Problem(GeminiProblem.Blocked)
            }
            val parts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray).orEmpty()
            val text = parts
                .mapNotNull { it as? JsonObject }
                .filter { (it["thought"] as? JsonPrimitive)?.booleanOrNull != true }
                .joinToString("") { (it["text"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            json.decodeFromString(ListSerializer(String.serializer()), text)
        }.getOrNull() ?: return GeminiAnswer.Problem(GeminiProblem.Failed)

        val usable = texts.size == lines.size &&
            texts.none { it.isBlank() || HangulPronunciation.needsHangul(it) }
        return if (usable) GeminiAnswer.Texts(texts.map(String::trim)) else GeminiAnswer.Problem(GeminiProblem.Failed)
    }

    /** Whether [key] is accepted, asked without spending any of its quota on text. */
    suspend fun checkKey(key: String): KeyCheck {
        if (key.isBlank()) return KeyCheck.Rejected
        val response = call(
            HttpRequest(
                url = MODEL_URL,
                headers = mapOf("x-goog-api-key" to key.trim(), "Accept" to "application/json"),
                callTimeoutMs = 15_000,
                connectTimeoutMs = 10_000,
            ),
        ) ?: return KeyCheck.Failed
        return when (problemOf(response)) {
            null -> KeyCheck.Ok
            GeminiProblem.KeyRejected -> KeyCheck.Rejected
            GeminiProblem.Quota -> KeyCheck.Quota
            else -> KeyCheck.Failed
        }
    }

    private suspend fun call(request: HttpRequest): HttpResponse? = try {
        withContext(ioDispatcher) { NetHttp.execute(request) }
    } catch (_: HttpException) {
        null
    }

    private fun problemOf(response: HttpResponse): GeminiProblem? = when {
        response.isSuccessful -> null
        response.code == 429 -> GeminiProblem.Quota
        response.code == 401 || response.code == 403 -> GeminiProblem.KeyRejected
        response.code == 400 && response.text().let { "API_KEY_INVALID" in it || "API key not valid" in it } ->
            GeminiProblem.KeyRejected
        else -> GeminiProblem.Failed
    }

    // ----------------------------------------------------------------- store

    private fun storeKey(trackId: String, slots: List<LyricsTranslation.TextSlot>): String {
        val source = buildString {
            append(trackId)
            slots.forEach { append('\u0000').append(it.text) }
        }
        return sha256(source.encodeToByteArray())
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private suspend fun read(key: String): Saved? = withContext(ioDispatcher) {
        storeMutex.withLock {
            val file = storeDir?.let { it / "$key.json.gz" } ?: return@withLock null
            if (!fs.exists(file)) return@withLock null
            runCatching {
                GzipSource(fs.source(file)).buffer().use { json.decodeFromString<Saved>(it.readUtf8()) }
            }.getOrNull()?.takeIf { it.version == STORE_VERSION }
        }
    }

    private suspend fun write(key: String, value: Saved) {
        withContext(ioDispatcher) {
            storeMutex.withLock {
                val directory = storeDir ?: return@withLock
                val temporary = directory / "$key.tmp"
                runCatching {
                    fs.createDirectories(directory)
                    GzipSink(fs.sink(temporary)).buffer().use { it.writeUtf8(json.encodeToString(value)) }
                    fs.atomicMove(temporary, directory / "$key.json.gz")
                }.onFailure { runCatching { fs.delete(temporary) } }
            }
        }
    }

    private suspend fun delete(key: String) {
        withContext(ioDispatcher) {
            storeMutex.withLock {
                val file = storeDir?.let { it / "$key.json.gz" } ?: return@withLock
                runCatching { fs.delete(file) }
            }
        }
    }

    /** How many songs are saved, and the space they take. */
    suspend fun usage(): Usage = withContext(ioDispatcher) {
        storeMutex.withLock {
            val directory = storeDir?.takeIf { fs.exists(it) } ?: return@withLock Usage(0, 0)
            val files = runCatching { fs.list(directory).filter { it.name.endsWith(".json.gz") } }.getOrDefault(emptyList())
            Usage(files.size, files.sumOf { fs.metadataOrNull(it)?.size ?: 0L })
        }
    }

    /** Forgets every saved pronunciation. */
    suspend fun clear() {
        withContext(ioDispatcher) {
            storeMutex.withLock {
                val directory = storeDir?.takeIf { fs.exists(it) } ?: return@withLock
                runCatching { fs.list(directory).forEach { fs.delete(it) } }
            }
        }
    }
}
