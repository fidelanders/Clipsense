package com.example.ai

import android.util.Log
import com.example.media.PreparedMediaPayload
import com.example.model.ChatTurn
import com.example.model.ParsedVideoIntelligence
import com.example.model.TranscriptSegment
import com.example.model.VideoAnalysis
import com.example.model.WordingItem
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "VideoIntelligenceSvc"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class VideoIntelligenceService {

    private val analysisSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "A clear, descriptive 3 to 8 word title for the video"),
            "language" to Schema.string(description = "Primary spoken language detected (e.g., English, Spanish)"),
            "toneAndMood" to Schema.string(description = "Two-word tone and delivery style (e.g., Informative • Engaging)"),
            "summary" to Schema.string(description = "Concise 2-4 sentence overview explaining what the video is all about"),
            "compiledSense" to Schema.string(
                description = "A rich, cohesive sense-making compilation tying the spoken transcript, visual context, main themes, and core conclusions together clearly."
            ),
            "feedback" to Schema.string(
                description = "Constructive feedback on the video's content clarity, pacing, audio/visual storytelling, strengths, and actionable improvements."
            ),
            "fullTranscript" to Schema.string(
                description = "Complete verbatim audio-to-text transcription of everything spoken in the recording."
            ),
            "detectedWordings" to Schema.array(
                description = "Notable phrases, exact quotes, recurring terms, or distinctive wordings detected in the audio or visuals.",
                items = Schema.obj(
                    properties = mapOf(
                        "phrase" to Schema.string(description = "Exact wording or key phrase detected"),
                        "context" to Schema.string(description = "Why this wording matters or what it refers to"),
                        "category" to Schema.string(description = "Short tag such as Key Quote, Core Term, Action Phrase, or Visual Text")
                    )
                )
            ),
            "transcriptSegments" to Schema.array(
                description = "Chronological timestamped segments of the spoken transcript.",
                items = Schema.obj(
                    properties = mapOf(
                        "timestamp" to Schema.string(description = "Timestamp in MM:SS format"),
                        "speaker" to Schema.string(description = "Speaker label such as Speaker 1 or Host"),
                        "text" to Schema.string(description = "Spoken text in this segment")
                    )
                )
            ),
            "actionItems" to Schema.array(
                description = "3 to 6 concrete takeaways, decisions, or next steps distilled from the video.",
                items = Schema.string()
            )
        )
    )

    private fun structuredConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = analysisSchema
        maxOutputTokens = 8192
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private fun chatConfig(level: ThinkingLevel) = generationConfig {
        maxOutputTokens = 2048
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryAnalysisModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = structuredConfig(ThinkingLevel.LOW),
            systemInstruction = content {
                text(
                    "You are ClipSense, an expert multimodal video analyst and transcription specialist. " +
                        "Transcribe all spoken audio faithfully to text, identify notable wordings and exact phrases, " +
                        "analyze visual and spoken context to give honest, helpful feedback on what the video is about, " +
                        "and compile everything together into coherent, practical sense."
                )
            }
        )
    }

    private val fallbackAnalysisModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = structuredConfig(ThinkingLevel.MINIMAL),
            systemInstruction = content {
                text(
                    "You are ClipSense, an expert multimodal video analyst and transcription specialist. " +
                        "Transcribe all spoken audio faithfully to text, identify notable wordings and exact phrases, " +
                        "analyze visual and spoken context to give honest, helpful feedback on what the video is about, " +
                        "and compile everything together into coherent, practical sense."
                )
            }
        )
    }

    private val primaryChatModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = chatConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackChatModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = chatConfig(ThinkingLevel.MINIMAL)
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun analyzeMedia(
        payload: PreparedMediaPayload,
        onStreamProgress: (Int) -> Unit = {}
    ): ParsedVideoIntelligence {
        val promptContent = buildMultimodalPrompt(payload)

        val jsonString = runWithFallback(
            primary = primaryAnalysisModel,
            fallback = fallbackAnalysisModel
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onStreamProgress(buffer.length)
                }
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("Gemini returned an empty analysis response.")
        }

        return parseAnalysisJson(jsonString)
    }

    suspend fun askFollowUp(
        analysis: VideoAnalysis,
        history: List<ChatTurn>,
        question: String
    ): String {
        val contextSeed = buildList<Content> {
            add(
                content("user") {
                    text(
                        "Here is the video analysis context for \"${analysis.title}\" (${analysis.durationLabel}):\n" +
                            "Summary: ${analysis.summary}\n" +
                            "Compiled Sense: ${analysis.compiledSense}\n" +
                            "Feedback: ${analysis.feedback}\n" +
                            "Transcript:\n${analysis.fullTranscript.take(12000)}"
                    )
                }
            )
            add(
                content("model") {
                    text("Got it. I have the full transcript, wording details, and compiled analysis ready. What would you like to explore?")
                }
            )
            history.forEach { turn ->
                add(content(if (turn.isUser) "user" else "model") { text(turn.text) })
            }
        }

        val reply = runWithFallback(
            primary = primaryChatModel,
            fallback = fallbackChatModel
        ) { model ->
            val chat = model.startChat(history = contextSeed)
            val buffer = StringBuilder()
            chat.sendMessageStream(question).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        if (reply.isBlank()) {
            throw IllegalStateException("Assistant returned an empty reply.")
        }
        return reply
    }

    private fun buildMultimodalPrompt(payload: PreparedMediaPayload): Content = content {
        text(
            """
            Analyze this media recording (${payload.sourceLabel}, duration: ${payload.durationLabel}).
            Processing context: ${payload.extractionNote}.

            Please perform ALL of the following tasks accurately:
            1. Transcribe ALL spoken audio word-for-word into fullTranscript and chronological timestamped transcriptSegments.
            2. Detect key wordings: extract notable quotes, recurring vocabulary, technical terms, or on-screen text in detectedWordings.
            3. Analyze what the video is all about (summary) and give constructive feedback on clarity, structure, pacing, and visual/audio effectiveness (feedback).
            4. Compile everything together into compiledSense: synthesize the audio transcript, detected wordings, and visual context so the user immediately understands the big picture, core narrative, and practical meaning.
            """.trimIndent()
        )
        val bytes = payload.primaryMediaBytes
        val mime = payload.primaryMediaMimeType
        if (bytes != null && !mime.isNullOrBlank()) {
            inlineData(bytes, mime)
        }
        payload.keyframes.forEach { frame ->
            image(frame)
        }
    }

    private fun parseAnalysisJson(jsonString: String): ParsedVideoIntelligence {
        val json = JSONObject(jsonString)

        val wordingsArray = json.optJSONArray("detectedWordings")
        val wordings = if (wordingsArray != null) {
            (0 until wordingsArray.length()).mapNotNull { idx ->
                val obj = wordingsArray.optJSONObject(idx) ?: return@mapNotNull null
                val phrase = obj.optString("phrase").trim()
                if (phrase.isEmpty()) null
                else WordingItem(
                    phrase = phrase,
                    context = obj.optString("context").trim(),
                    category = obj.optString("category", "Key Term").trim()
                )
            }
        } else {
            emptyList()
        }

        val segmentsArray = json.optJSONArray("transcriptSegments")
        val segments = if (segmentsArray != null) {
            (0 until segmentsArray.length()).mapNotNull { idx ->
                val obj = segmentsArray.optJSONObject(idx) ?: return@mapNotNull null
                val text = obj.optString("text").trim()
                if (text.isEmpty()) null
                else TranscriptSegment(
                    timestamp = obj.optString("timestamp", "00:00").trim(),
                    speaker = obj.optString("speaker", "Speaker").trim(),
                    text = text
                )
            }
        } else {
            emptyList()
        }

        val actionsArray = json.optJSONArray("actionItems")
        val actionItems = if (actionsArray != null) {
            (0 until actionsArray.length()).mapNotNull { idx ->
                actionsArray.optString(idx).trim().takeIf { it.isNotEmpty() }
            }
        } else {
            emptyList()
        }

        return ParsedVideoIntelligence(
            title = json.optString("title", "Video Analysis").trim().ifEmpty { "Video Analysis" },
            language = json.optString("language", "Detected").trim().ifEmpty { "Detected" },
            toneAndMood = json.optString("toneAndMood", "Informative").trim().ifEmpty { "Informative" },
            summary = json.optString("summary", "").trim(),
            compiledSense = json.optString("compiledSense", "").trim(),
            feedback = json.optString("feedback", "").trim(),
            fullTranscript = json.optString("fullTranscript", "").trim(),
            detectedWordings = wordings,
            transcriptSegments = segments,
            actionItems = actionItems
        )
    }
}
