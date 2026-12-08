package com.example.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class VideoSourceType(val label: String) {
    URL("Web Link"),
    DRIVE("Google Drive"),
    DEVICE("Device File");

    companion object {
        fun fromRaw(raw: String?): VideoSourceType =
            entries.firstOrNull { it.name == raw } ?: URL
    }
}

@Keep
@IgnoreExtraProperties
data class WordingItem(
    val phrase: String = "",
    val context: String = "",
    val category: String = ""
) {
    fun toMap(): Map<String, Any> = mapOf(
        "phrase" to phrase.take(200),
        "context" to context.take(400),
        "category" to category.take(60)
    )
}

@Keep
@IgnoreExtraProperties
data class TranscriptSegment(
    val timestamp: String = "",
    val speaker: String = "",
    val text: String = ""
) {
    fun toMap(): Map<String, Any> = mapOf(
        "timestamp" to timestamp.take(30),
        "speaker" to speaker.take(80),
        "text" to text.take(2000)
    )
}

@Keep
@IgnoreExtraProperties
data class VideoAnalysis(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val sourceType: String = VideoSourceType.URL.name,
    val sourceLabel: String = "",
    val sourceUrl: String? = null,
    val durationLabel: String = "Unknown",
    val language: String = "Detected",
    val toneAndMood: String = "Informative",
    val summary: String = "",
    val compiledSense: String = "",
    val feedback: String = "",
    val fullTranscript: String = "",
    val detectedWordings: List<WordingItem> = emptyList(),
    val transcriptSegments: List<TranscriptSegment> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val userNotes: String = "",
    val starred: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val resolvedSourceType: VideoSourceType
        get() = VideoSourceType.fromRaw(sourceType)

    fun toCreateMap(uid: String): Map<String, Any> {
        val raw = mutableMapOf<String, Any?>(
            "userId" to uid,
            "title" to title.ifBlank { "Untitled Video" }.take(200),
            "sourceType" to VideoSourceType.fromRaw(sourceType).name,
            "sourceLabel" to sourceLabel.ifBlank { "Video Recording" }.take(300),
            "sourceUrl" to sourceUrl?.takeIf { it.isNotBlank() }?.take(2048),
            "durationLabel" to durationLabel.ifBlank { "Unknown" }.take(40),
            "language" to language.ifBlank { "Unknown" }.take(60),
            "toneAndMood" to toneAndMood.ifBlank { "Neutral" }.take(120),
            "summary" to summary.ifBlank { "No summary generated." }.take(5000),
            "compiledSense" to compiledSense.ifBlank { "No synthesis generated." }.take(30000),
            "feedback" to feedback.ifBlank { "No feedback generated." }.take(15000),
            "fullTranscript" to fullTranscript.take(100000),
            "detectedWordings" to detectedWordings.take(40).map { it.toMap() },
            "transcriptSegments" to transcriptSegments.take(250).map { it.toMap() },
            "actionItems" to actionItems.take(30).map { it.take(500) },
            "userNotes" to userNotes.take(10000),
            "starred" to starred,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        @Suppress("UNCHECKED_CAST")
        return raw.filterValues { it != null } as Map<String, Any>
    }
}

data class ParsedVideoIntelligence(
    val title: String,
    val language: String,
    val toneAndMood: String,
    val summary: String,
    val compiledSense: String,
    val feedback: String,
    val fullTranscript: String,
    val detectedWordings: List<WordingItem>,
    val transcriptSegments: List<TranscriptSegment>,
    val actionItems: List<String>
)

data class ChatTurn(
    val isUser: Boolean,
    val text: String
)
