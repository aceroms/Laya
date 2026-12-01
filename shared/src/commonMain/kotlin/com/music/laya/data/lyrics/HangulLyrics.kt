package com.music.laya.data.lyrics

import com.music.laya.data.MonotonicClock
import com.music.laya.data.TrackLog
import com.music.laya.data.lyrics.HangulPronunciation.Language
import com.music.laya.platform.HttpException
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import com.music.laya.platform.sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
 * When the first fails, the second is tried. With Gemini first, the rules'
 * version is shown at once and Gemini's replaces it when it comes ([refine]).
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
     * [geminiPending] marks the rules' version shown while Gemini, which came
     * first, is still writing its own: [refine] waits for that one.
     */
    data class Note(
        val method: Method,
        val geminiProblem: GeminiProblem?,
        val fromStore: Boolean,
        val geminiPending: Boolean = false,
    )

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

    private const val API_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    // The -latest alias follows Google's current Flash model; the key check
    // asks about it because it never retires.
    private const val LATEST_MODEL = "gemini-flash-latest"

    /** A model to ask, and how hard it may think first (null: its default). */
    private data class GeminiModel(val name: String, val thinkingLevel: String?)

    // Respelling lyrics needs no reasoning. The current Flash behind the
    // -latest alias (3.8) thinks at "medium" unless told otherwise, cannot go
    // below "low", and took over 30 seconds for one song even at "low".
    // 3.6 Flash takes "minimal"; 3.5 Flash-Lite thinks minimally by default
    // and is the quickest. A model Google no longer serves, a setting it does
    // not take, or one that has let a request time out moves on to the next
    // for the rest of the run.
    private val MODELS = listOf(
        GeminiModel("gemini-3.6-flash", "minimal"),
        GeminiModel("gemini-3.5-flash-lite", null),
        GeminiModel(LATEST_MODEL, "low"),
        GeminiModel(LATEST_MODEL, null),
    )

    @Volatile
    private var firstModel = 0

    // Small requests, a few at a time: one bad line count costs only its own
    // chunk, and a long song is not one long wait.
    private const val MAX_LINES_PER_REQUEST = 15
    private const val PARALLEL_REQUESTS = 3
    private const val REQUEST_TIMEOUT_MS = 45_000L

    // A chunk gives up after this many models have timed out or answered
    // something unusable for it.
    private const val MAX_MISSES_PER_CHUNK = 2

    // An answer is a few dozen tokens a line. The cap is far above that, and
    // stops a model that has started repeating itself long before the
    // timeout, so the log can show what it was writing.
    private const val OUTPUT_TOKENS_BASE = 1024
    private const val OUTPUT_TOKENS_PER_LINE = 100
    private const val STORE_VERSION = 1
    private const val TAG = "HangulLyrics"
    private const val MAX_LOGGED_WORDS = 20

    private val json = Json { ignoreUnknownKeys = true }
    private val storeMutex = Mutex()
    private val fs get() = FileSystem.SYSTEM

    @Serializable
    private data class Saved(
        val version: Int = STORE_VERSION,
        val method: Method,
        val geminiProblem: GeminiProblem? = null,
        val texts: List<String>,
        /** The rules' version, kept while Gemini writes its own; see [Note.geminiPending]. */
        val geminiPending: Boolean = false,
    )

    /**
     * The Hangul pronunciation of [lines]: the saved one if there is one (and
     * [regenerate] is false), otherwise newly made and saved. With Gemini
     * first and a key, a new one is the rules' version marked
     * [Note.geminiPending]; [refine] then gets Gemini's.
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
        // Made at most once: it is both a method of its own and what fills the
        // lines Gemini left unread.
        var ruleTried = false
        var ruleTexts: List<String>? = null
        suspend fun rule(): List<String>? {
            if (!ruleTried) {
                ruleTried = true
                ruleTexts = byRule(trackId, lines, slots, targetLanguageTag)
            }
            return ruleTexts
        }
        // Gemini first, with a key: the rules' version right away, Gemini's
        // written in the background ([refine]) and swapped in when it is done.
        // Only when the rules have nothing does the listener wait for Gemini.
        if (geminiFirst && geminiKey.isNotBlank()) {
            rule()?.let { texts ->
                write(key, Saved(method = Method.Rule, texts = texts, geminiPending = true))
                return Result.Ready(
                    LyricsTranslation.rebuild(lines, slots, texts),
                    Note(Method.Rule, geminiProblem = null, fromStore = false, geminiPending = true),
                )
            }
        }
        for (method in order) {
            val texts = when (method) {
                Method.Rule -> rule()
                Method.Gemini -> when (val answer = byGemini(trackId, geminiKey, slots, wanted)) {
                    is GeminiAnswer.Texts -> if (answer.unfinished.isEmpty()) {
                        answer.texts
                    } else {
                        // A line or two still in kana or kanji does not throw the rest away.
                        val fill = rule()
                        TrackLog.d(
                            TAG,
                            "Gemini left ${answer.unfinished.size} line(s) unread; " +
                                if (fill != null) "the rules filled them" else "kept as Gemini wrote them",
                            about = trackId,
                        )
                        answer.texts.mapIndexed { index, text ->
                            if (fill != null && index in answer.unfinished) fill[index] else text
                        }
                    }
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
            Note(saved.method, saved.geminiProblem, fromStore = true, geminiPending = saved.geminiPending),
        )
    }

    // Gemini's versions being written, one per song and lyric sheet. They run
    // outside the lyric panel, so closing the player does not throw away a
    // request already paid for: the answer is saved, and read back next time.
    private val refineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refineMutex = Mutex()
    private val refining = HashMap<String, Deferred<Result>>()

    /**
     * Gemini's pronunciation of [lines], to replace the rules' version
     * [pronounce] answered with [Note.geminiPending]. Saved when it comes;
     * when Gemini fails, the rules' version stays, marked as a stand-in, and
     * [Result.Unavailable] says why.
     */
    suspend fun refine(trackId: String, lines: List<LyricLine>, geminiKey: String): Result {
        if (geminiKey.isBlank()) return Result.Unavailable(GeminiProblem.NoKey)
        val slots = LyricsTranslation.flatten(lines)
        val wanted = slots.indices.filter { HangulPronunciation.needsHangul(slots[it].text) }
        if (wanted.isEmpty()) return Result.AlreadyReadable
        val key = storeKey(trackId, slots)
        val job = refineMutex.withLock {
            refining[key]?.takeIf { it.isActive }
                ?: refineScope.async { refineNow(trackId, lines, slots, wanted, key, geminiKey.trim()) }
                    .also { refining[key] = it }
        }
        val result = job.await()
        refineMutex.withLock { if (refining[key] === job) refining.remove(key) }
        return result
    }

    private suspend fun refineNow(
        trackId: String,
        lines: List<LyricLine>,
        slots: List<LyricsTranslation.TextSlot>,
        wanted: List<Int>,
        key: String,
        geminiKey: String,
    ): Result {
        val rules = read(key)?.takeIf { it.texts.size == slots.size && it.method == Method.Rule }?.texts
        return when (val answer = byGemini(trackId, geminiKey, slots, wanted)) {
            is GeminiAnswer.Texts -> {
                val texts = if (answer.unfinished.isEmpty() || rules == null) {
                    answer.texts
                } else {
                    TrackLog.d(TAG, "Gemini left ${answer.unfinished.size} line(s) unread; the rules filled them", about = trackId)
                    answer.texts.mapIndexed { index, text -> if (index in answer.unfinished) rules[index] else text }
                }
                write(key, Saved(method = Method.Gemini, texts = texts))
                Result.Ready(LyricsTranslation.rebuild(lines, slots, texts), Note(Method.Gemini, null, fromStore = false))
            }
            is GeminiAnswer.Problem -> {
                rules?.let { write(key, Saved(method = Method.Rule, geminiProblem = answer.problem, texts = it)) }
                Result.Unavailable(answer.problem)
            }
        }
    }

    // ------------------------------------------------------------------ rule

    private suspend fun byRule(
        trackId: String,
        lines: List<LyricLine>,
        slots: List<LyricsTranslation.TextSlot>,
        targetLanguageTag: String,
    ): List<String>? {
        val latin = LyricsTranslation.romanize(trackId, lines, targetLanguageTag)
            as? LyricsTranslation.RomanizationResult.Romanized
        if (latin == null) {
            TrackLog.w(TAG, "rules: no Latin romanization to respell", about = trackId)
            return null
        }
        val romanized = LyricsTranslation.flatten(latin.lines)
        if (romanized.size != slots.size) {
            TrackLog.w(TAG, "rules: romanization has ${romanized.size} lines for ${slots.size}", about = trackId)
            return null
        }
        val songLanguage = HangulPronunciation.languageOf(latin.sourceLanguage)
        // Words the rules could not read and the original did not write in
        // Latin letters: what the log needs to show when a line stays in Latin.
        val unread = LinkedHashSet<String>()
        val texts = slots.mapIndexed { index, slot ->
            val original = slot.text
            when {
                HangulPronunciation.needsHangul(original) -> {
                    // Kana settles it; a line of Han characters alone goes by the song.
                    val language = if (HangulPronunciation.hasKana(original)) {
                        Language.Japanese
                    } else {
                        songLanguage ?: Language.Japanese
                    }
                    HangulPronunciation.fromRomanized(original, romanized[index].text, language, unread)
                }
                HangulPronunciation.hasOtherScript(original) -> romanized[index].text
                else -> original
            }
        }
        TrackLog.d(
            TAG,
            buildString {
                append("rules: ${slots.size} lines from '${latin.sourceLanguage}' romanization")
                if (unread.isNotEmpty()) {
                    append("; left in Latin letters: ")
                    append(unread.take(MAX_LOGGED_WORDS).joinToString(", "))
                    if (unread.size > MAX_LOGGED_WORDS) append(" …(+${unread.size - MAX_LOGGED_WORDS})")
                }
            },
            about = trackId,
        )
        return texts
    }

    // ---------------------------------------------------------------- gemini

    private sealed interface GeminiAnswer {
        /**
         * One text per slot. [unfinished] are the slots Gemini answered blank
         * or still in kana or kanji, for the rules to fill.
         */
        data class Texts(val texts: List<String>, val unfinished: Set<Int> = emptySet()) : GeminiAnswer
        data class Problem(val problem: GeminiProblem) : GeminiAnswer
    }

    private suspend fun byGemini(
        trackId: String,
        key: String,
        slots: List<LyricsTranslation.TextSlot>,
        wanted: List<Int>,
    ): GeminiAnswer {
        if (key.isBlank()) return GeminiAnswer.Problem(GeminiProblem.NoKey)
        val started = MonotonicClock.nowMs()
        val chunks = wanted.chunked(MAX_LINES_PER_REQUEST)
        val gate = Semaphore(PARALLEL_REQUESTS)
        val answers = coroutineScope {
            chunks.map { chunk ->
                async { gate.withPermit { askGemini(trackId, key.trim(), chunk.map { slots[it].text }) } }
            }.awaitAll()
        }
        val elapsed = MonotonicClock.nowMs() - started
        answers.firstNotNullOfOrNull { it as? GeminiAnswer.Problem }?.let { failed ->
            TrackLog.w(TAG, "Gemini gave up: ${failed.problem} after ${elapsed}ms", about = trackId)
            return failed
        }
        val texts = slots.map { it.text }.toMutableList()
        val unfinished = LinkedHashSet<Int>()
        chunks.forEachIndexed { c, chunk ->
            val answer = answers[c] as GeminiAnswer.Texts
            chunk.forEachIndexed { n, index ->
                val text = answer.texts[n]
                if (text.isBlank() || HangulPronunciation.needsHangul(text)) unfinished += index
                texts[index] = text
            }
        }
        TrackLog.d(
            TAG,
            "Gemini: ${wanted.size} lines in ${chunks.size} request(s), ${elapsed}ms",
            about = trackId,
        )
        return GeminiAnswer.Texts(texts, unfinished)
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

    private fun geminiRequest(model: GeminiModel, key: String, lines: List<String>): HttpRequest {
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
                put("maxOutputTokens", OUTPUT_TOKENS_BASE + OUTPUT_TOKENS_PER_LINE * lines.size)
                model.thinkingLevel?.let { level ->
                    putJsonObject("thinkingConfig") { put("thinkingLevel", level) }
                }
            }
        }
        return HttpRequest(
            url = "$API_URL/${model.name}:generateContent",
            method = "POST",
            headers = mapOf("x-goog-api-key" to key, "Accept" to "application/json"),
            body = body.toString().encodeToByteArray(),
            contentType = "application/json",
            callTimeoutMs = REQUEST_TIMEOUT_MS,
            connectTimeoutMs = 10_000,
        )
    }

    /**
     * One chunk of lines, answered with one text per line, in order. Goes
     * down [MODELS] from [firstModel]: a model Google does not serve (404) or
     * a setting it does not take (400) is skipped for the rest of the run;
     * one that is busy or out of quota for the moment (429, 5xx) only for
     * this chunk. A timeout (for the run) or an unusable answer (for this
     * chunk) moves on too, [MAX_MISSES_PER_CHUNK] times at most; any other
     * failure to connect ends it, as another model is behind the same
     * connection.
     */
    private suspend fun askGemini(trackId: String, key: String, lines: List<String>): GeminiAnswer {
        val started = MonotonicClock.nowMs()
        var lastProblem = GeminiProblem.Failed
        var misses = 0
        var index = firstModel
        while (index < MODELS.size) {
            val model = MODELS[index]
            val asked = MonotonicClock.nowMs()
            var failure: String? = null
            val response = call(geminiRequest(model, key, lines)) { failure = it }
            val elapsed = MonotonicClock.nowMs() - asked
            if (response == null) {
                val reason = failure ?: "unknown"
                TrackLog.w(TAG, "Gemini ${model.name}: no answer after ${elapsed}ms: $reason", about = trackId)
                val timedOut = "timeout" in reason.lowercase() || "timed out" in reason.lowercase()
                if (!timedOut || ++misses >= MAX_MISSES_PER_CHUNK || index == MODELS.lastIndex) {
                    return GeminiAnswer.Problem(GeminiProblem.Failed)
                }
                firstModel = minOf(MODELS.lastIndex, maxOf(firstModel, index + 1))
                index++
                continue
            }
            val problem = problemOf(response)
            if (problem == null) {
                val answer = readAnswer(trackId, model, response, lines.size, elapsed)
                val unusable = answer is GeminiAnswer.Problem && answer.problem == GeminiProblem.Failed
                if (!unusable || ++misses >= MAX_MISSES_PER_CHUNK || index == MODELS.lastIndex) return answer
                TrackLog.d(TAG, "Gemini: asking the next model for this chunk", about = trackId)
                index++
                continue
            }
            val why = "HTTP ${response.code} ${errorSummary(response)}"
            val skipForRun = response.code == 404 ||
                (response.code == 400 && problem != GeminiProblem.KeyRejected) ||
                // A free key gets no requests at all for some models.
                (response.code == 429 && "limit: 0" in response.text())
            val skipForChunk = response.code == 429 || response.code >= 500
            if (!skipForRun && !skipForChunk) {
                TrackLog.w(TAG, "Gemini ${model.name}: $why after ${elapsed}ms", about = trackId)
                return GeminiAnswer.Problem(problem)
            }
            TrackLog.d(TAG, "Gemini ${model.name}: $why; trying the next model", about = trackId)
            // The last model always stays in reach, so one odd answer cannot switch Gemini off.
            if (skipForRun) firstModel = minOf(MODELS.lastIndex, maxOf(firstModel, index + 1))
            lastProblem = problem
            index++
        }
        TrackLog.w(TAG, "Gemini: every model refused ($lastProblem) after ${MonotonicClock.nowMs() - started}ms", about = trackId)
        return GeminiAnswer.Problem(lastProblem)
    }

    private fun readAnswer(
        trackId: String,
        model: GeminiModel,
        response: HttpResponse,
        expected: Int,
        elapsed: Long,
    ): GeminiAnswer {
        var finish: String? = null
        var tokens = ""
        var written = ""
        val texts = runCatching {
            val root = json.parseToJsonElement(response.text()) as JsonObject
            (root["usageMetadata"] as? JsonObject)?.let { usage ->
                fun count(name: String) = (usage[name] as? JsonPrimitive)?.contentOrNull ?: "0"
                tokens = " (thinking ${count("thoughtsTokenCount")}, answer ${count("candidatesTokenCount")} tokens)"
            }
            if ((root["promptFeedback"] as? JsonObject)?.get("blockReason") != null) {
                TrackLog.w(TAG, "Gemini ${model.name} blocked the prompt after ${elapsed}ms", about = trackId)
                return GeminiAnswer.Problem(GeminiProblem.Blocked)
            }
            val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
            if (candidate == null) {
                TrackLog.w(TAG, "Gemini ${model.name} answered no candidate after ${elapsed}ms", about = trackId)
                return GeminiAnswer.Problem(GeminiProblem.Blocked)
            }
            finish = (candidate["finishReason"] as? JsonPrimitive)?.contentOrNull
            if (finish != null && finish != "STOP" && finish != "MAX_TOKENS") {
                // SAFETY, RECITATION, BLOCKLIST, PROHIBITED_CONTENT, …
                TrackLog.w(TAG, "Gemini ${model.name} stopped: $finish after ${elapsed}ms", about = trackId)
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
            written = text
            json.decodeFromString(ListSerializer(String.serializer()), text)
        }.getOrNull()
        if (texts == null) {
            // Its start and end show whether it looped, wandered off or was cut short.
            val shape = if (written.length <= 160) written else written.take(80) + " … " + written.takeLast(80)
            TrackLog.w(
                TAG,
                "Gemini ${model.name}: unreadable answer (finish=${finish ?: "?"}, ${written.length} chars) " +
                    "after ${elapsed}ms$tokens: ${shape.replace('\n', ' ')}",
                about = trackId,
            )
            return GeminiAnswer.Problem(GeminiProblem.Failed)
        }
        if (texts.size != expected) {
            TrackLog.w(TAG, "Gemini ${model.name}: ${texts.size} lines back for $expected after ${elapsed}ms", about = trackId)
            return GeminiAnswer.Problem(GeminiProblem.Failed)
        }
        TrackLog.d(TAG, "Gemini ${model.name}: $expected lines in ${elapsed}ms$tokens", about = trackId)
        return GeminiAnswer.Texts(texts.map(String::trim))
    }

    /** Google's error status and the start of its message; never the request, so never the key. */
    private fun errorSummary(response: HttpResponse): String = runCatching {
        val error = (json.parseToJsonElement(response.text()) as JsonObject)["error"] as JsonObject
        val status = (error["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val message = (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(160)
        listOf(status, message).filter { it.isNotBlank() }.joinToString(": ")
    }.getOrNull().orEmpty()

    /** Whether [key] is accepted, asked without spending any of its quota on text. */
    suspend fun checkKey(key: String): KeyCheck {
        if (key.isBlank()) return KeyCheck.Rejected
        val response = call(
            HttpRequest(
                url = "$API_URL/$LATEST_MODEL",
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

    private suspend fun call(request: HttpRequest, onFailure: ((String) -> Unit)? = null): HttpResponse? = try {
        withContext(ioDispatcher) { NetHttp.execute(request) }
    } catch (e: HttpException) {
        onFailure?.invoke(e.message ?: "transport failure")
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
