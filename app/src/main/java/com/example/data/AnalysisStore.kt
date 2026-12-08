package com.example.data

import android.content.Context
import com.example.model.TranscriptSegment
import com.example.model.VideoAnalysis
import com.example.model.WordingItem
import com.google.firebase.Timestamp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.UUID

interface AnalysisStore {
    fun observeAnalyses(): Flow<List<VideoAnalysis>>
    fun observeAnalysis(analysisId: String): Flow<VideoAnalysis?>
    suspend fun createAnalysis(analysis: VideoAnalysis): Result<String>
    suspend fun updateAnalysisMeta(
        analysisId: String,
        title: String,
        userNotes: String,
        starred: Boolean
    ): Result<Unit>
    suspend fun deleteAnalysis(analysisId: String): Result<Unit>
}

class FirestoreAnalysisStore(
    private val repository: VideoAnalysisRepository,
    private val userId: String
) : AnalysisStore {
    override fun observeAnalyses(): Flow<List<VideoAnalysis>> =
        repository.observeAnalyses(userId)

    override fun observeAnalysis(analysisId: String): Flow<VideoAnalysis?> =
        repository.observeAnalysis(userId, analysisId)

    override suspend fun createAnalysis(analysis: VideoAnalysis): Result<String> =
        repository.createAnalysis(userId, analysis)

    override suspend fun updateAnalysisMeta(
        analysisId: String,
        title: String,
        userNotes: String,
        starred: Boolean
    ): Result<Unit> =
        repository.updateAnalysisMeta(userId, analysisId, title, userNotes, starred)

    override suspend fun deleteAnalysis(analysisId: String): Result<Unit> =
        repository.deleteAnalysis(userId, analysisId)
}

class LocalAnalysisStore(context: Context) : AnalysisStore {
    private val storageFile = File(context.applicationContext.filesDir, "clipsense_local_analyses.json")
    private val mutex = Mutex()
    private val itemsState = MutableStateFlow(loadFromDisk())

    override fun observeAnalyses(): Flow<List<VideoAnalysis>> = itemsState

    override fun observeAnalysis(analysisId: String): Flow<VideoAnalysis?> =
        itemsState.map { list -> list.firstOrNull { it.id == analysisId } }

    override suspend fun createAnalysis(analysis: VideoAnalysis): Result<String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val now = Timestamp.now()
                val newId = UUID.randomUUID().toString()
                val stored = analysis.copy(
                    id = newId,
                    userId = "local_test",
                    createdAt = now,
                    updatedAt = now
                )
                val updated = listOf(stored) + itemsState.value
                persistToDisk(updated)
                itemsState.value = updated
                Result.success(newId)
            }
        }

    override suspend fun updateAnalysisMeta(
        analysisId: String,
        title: String,
        userNotes: String,
        starred: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Timestamp.now()
            val updated = itemsState.value.map { item ->
                if (item.id == analysisId) {
                    item.copy(
                        title = title.trim().ifBlank { "Untitled Video" }.take(200),
                        userNotes = userNotes.take(10000),
                        starred = starred,
                        updatedAt = now
                    )
                } else {
                    item
                }
            }
            persistToDisk(updated)
            itemsState.value = updated
            Result.success(Unit)
        }
    }

    override suspend fun deleteAnalysis(analysisId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = itemsState.value.filterNot { it.id == analysisId }
                persistToDisk(updated)
                itemsState.value = updated
                Result.success(Unit)
            }
        }

    private fun loadFromDisk(): List<VideoAnalysis> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(storageFile.readText())
            (0 until array.length()).mapNotNull { idx ->
                val obj = array.optJSONObject(idx) ?: return@mapNotNull null
                fromJson(obj)
            }
        }.getOrDefault(emptyList())
    }

    private fun persistToDisk(items: List<VideoAnalysis>) {
        runCatching {
            val array = JSONArray()
            items.forEach { array.put(toJson(it)) }
            storageFile.writeText(array.toString())
        }
    }

    private fun toJson(item: VideoAnalysis): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("userId", item.userId)
        put("title", item.title)
        put("sourceType", item.sourceType)
        put("sourceLabel", item.sourceLabel)
        put("sourceUrl", item.sourceUrl ?: JSONObject.NULL)
        put("durationLabel", item.durationLabel)
        put("language", item.language)
        put("toneAndMood", item.toneAndMood)
        put("summary", item.summary)
        put("compiledSense", item.compiledSense)
        put("feedback", item.feedback)
        put("fullTranscript", item.fullTranscript)
        put("userNotes", item.userNotes)
        put("starred", item.starred)
        put("createdAtMs", item.createdAt?.toDate()?.time ?: System.currentTimeMillis())
        put("updatedAtMs", item.updatedAt?.toDate()?.time ?: System.currentTimeMillis())

        val wordingsJson = JSONArray()
        item.detectedWordings.forEach { w ->
            wordingsJson.put(
                JSONObject().apply {
                    put("phrase", w.phrase)
                    put("context", w.context)
                    put("category", w.category)
                }
            )
        }
        put("detectedWordings", wordingsJson)

        val segmentsJson = JSONArray()
        item.transcriptSegments.forEach { s ->
            segmentsJson.put(
                JSONObject().apply {
                    put("timestamp", s.timestamp)
                    put("speaker", s.speaker)
                    put("text", s.text)
                }
            )
        }
        put("transcriptSegments", segmentsJson)

        val actionsJson = JSONArray()
        item.actionItems.forEach { actionsJson.put(it) }
        put("actionItems", actionsJson)
    }

    private fun fromJson(obj: JSONObject): VideoAnalysis {
        val wordings = mutableListOf<WordingItem>()
        val wordingsJson = obj.optJSONArray("detectedWordings")
        if (wordingsJson != null) {
            for (i in 0 until wordingsJson.length()) {
                val w = wordingsJson.optJSONObject(i) ?: continue
                wordings.add(
                    WordingItem(
                        phrase = w.optString("phrase"),
                        context = w.optString("context"),
                        category = w.optString("category")
                    )
                )
            }
        }

        val segments = mutableListOf<TranscriptSegment>()
        val segmentsJson = obj.optJSONArray("transcriptSegments")
        if (segmentsJson != null) {
            for (i in 0 until segmentsJson.length()) {
                val s = segmentsJson.optJSONObject(i) ?: continue
                segments.add(
                    TranscriptSegment(
                        timestamp = s.optString("timestamp"),
                        speaker = s.optString("speaker"),
                        text = s.optString("text")
                    )
                )
            }
        }

        val actions = mutableListOf<String>()
        val actionsJson = obj.optJSONArray("actionItems")
        if (actionsJson != null) {
            for (i in 0 until actionsJson.length()) {
                actionsJson.optString(i).takeIf { it.isNotBlank() }?.let { actions.add(it) }
            }
        }

        val createdMs = obj.optLong("createdAtMs", System.currentTimeMillis())
        val updatedMs = obj.optLong("updatedAtMs", createdMs)

        return VideoAnalysis(
            id = obj.optString("id"),
            userId = obj.optString("userId", "local_test"),
            title = obj.optString("title"),
            sourceType = obj.optString("sourceType", "URL"),
            sourceLabel = obj.optString("sourceLabel"),
            sourceUrl = if (obj.isNull("sourceUrl")) null else obj.optString("sourceUrl").takeIf { it.isNotBlank() },
            durationLabel = obj.optString("durationLabel", "Unknown"),
            language = obj.optString("language", "Detected"),
            toneAndMood = obj.optString("toneAndMood", "Informative"),
            summary = obj.optString("summary"),
            compiledSense = obj.optString("compiledSense"),
            feedback = obj.optString("feedback"),
            fullTranscript = obj.optString("fullTranscript"),
            detectedWordings = wordings,
            transcriptSegments = segments,
            actionItems = actions,
            userNotes = obj.optString("userNotes"),
            starred = obj.optBoolean("starred", false),
            createdAt = Timestamp(Date(createdMs)),
            updatedAt = Timestamp(Date(updatedMs))
        )
    }
}
