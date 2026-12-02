package com.example.anatomylens.ai

import android.content.Context
import android.util.Log
import com.example.anatomylens.BuildConfig
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.StructureInfo
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Identifies which AI backend produced a chat response so the UI can show a transparent badge.
 */
enum class AiBackendSource(val badgeLabel: String) {
    CLOUD_GEMINI("Cloud Gemini"),
    ON_DEVICE_NANO("On-Device Nano"),
    LOCAL_CATALOG("Offline Guide"),
}

/**
 * Single message entry displayed in the Gemini Anatomy Tutor chat timeline.
 */
data class ChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val source: AiBackendSource? = null,
    val focusedStructureId: Int = -1,
    val focusedBodyPart: BodyPart? = null,
    val relatedStructures: List<AnatomyStructureEntry> = emptyList(),
    val followUps: List<String> = emptyList(),
    val needsApiKeyHint: Boolean = false,
)

/**
 * Structured answer returned by [GeminiAnatomyService] to drive both the chat UI and 3D zoom.
 */
data class GeminiReply(
    val answer: String,
    val primaryStructureId: Int = -1,
    val bodyPart: BodyPart? = null,
    val relatedStructureIds: List<Int> = emptyList(),
    val followUpSuggestions: List<String> = emptyList(),
    val source: AiBackendSource = AiBackendSource.CLOUD_GEMINI,
    val needsApiKeyHint: Boolean = false,
)

/**
 * Stores and retrieves the user's optional free Google AI Studio API key.
 *
 * Checks the user-entered preference in `SharedPreferences` first, then falls back to the
 * build-time `BuildConfig.GEMINI_API_KEY` read from `local.properties`.
 */
object GeminiKeyStore {
    private const val PREFS_NAME = "AnatomyLensPrefs"
    private const val KEY_API = "geminiApiKey"

    /** Returns the active Gemini API key, or an empty string if none is configured. */
    fun getApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_API, null)?.trim().orEmpty()
        return saved.ifEmpty { BuildConfig.GEMINI_API_KEY.trim() }
    }

    /** Saves a user-provided Google AI Studio API key into app preferences. */
    fun saveApiKey(context: Context, key: String) {
        val cleaned = key.trim().trim('"')
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API, cleaned)
            .apply()
    }

    /** Returns true if either a runtime key or build-time `local.properties` key is present. */
    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotEmpty()
}

/**
 * Pure Kotlin parsers for Cloud Gemini JSON responses and On-Device Gemini Nano text responses.
 *
 * Extracted as an internal object so all parsing edge cases can be verified in JVM unit tests.
 */
internal object GeminiResponseParser {
    private val FENCE_START = Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE)
    private val FENCE_END = Regex("\\s*```$")
    private val NANO_TARGET_LINE = Regex("^ANATOMY_TARGET:\\s*(.+)$", RegexOption.IGNORE_CASE)

    /**
     * Parses a structured JSON payload returned by the Gemini `generateContent` REST endpoint.
     *
     * Tolerates optional markdown code fences and extracts `answer`, `primaryStructureId`,
     * `bodyPart`, `relatedStructureIds`, and `followUpSuggestions`.
     */
    fun parseCloudJson(
        rawText: String,
        source: AiBackendSource = AiBackendSource.CLOUD_GEMINI,
    ): GeminiReply? {
        val cleaned = rawText.trim()
            .replace(FENCE_START, "")
            .replace(FENCE_END, "")
            .trim()
        if (cleaned.isEmpty()) return null

        return try {
            val obj = JSONObject(cleaned)
            val answer = obj.optString("answer", "").trim()
            if (answer.isEmpty()) return null

            val primaryId = obj.optInt("primaryStructureId", -1)
            val bodyPart = parseBodyPart(obj.optString("bodyPart", "NONE"))

            val related = ArrayList<Int>()
            val relArr = obj.optJSONArray("relatedStructureIds")
            if (relArr != null) {
                for (i in 0 until relArr.length()) {
                    val id = relArr.optInt(i, -1)
                    if (id >= 0 && id != primaryId && id !in related) {
                        related += id
                    }
                    if (related.size >= 4) break
                }
            }

            val followUps = ArrayList<String>()
            val fuArr = obj.optJSONArray("followUpSuggestions")
            if (fuArr != null) {
                for (i in 0 until fuArr.length()) {
                    val s = fuArr.optString(i, "").trim()
                    if (s.isNotEmpty()) followUps += s
                    if (followUps.size >= 3) break
                }
            }

            GeminiReply(
                answer = answer,
                primaryStructureId = primaryId,
                bodyPart = bodyPart,
                relatedStructureIds = related,
                followUpSuggestions = followUps,
                source = source,
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses an On-Device Gemini Nano response whose first line specifies `ANATOMY_TARGET: ...`.
     */
    fun parseNanoResponse(
        rawText: String,
        resolver: AnatomyTargetResolver,
        fallbackHint: ResolvedAnatomyTarget? = null,
    ): GeminiReply {
        val lines = rawText.trim().lines()
        var targetHint: String? = null
        val bodyLines = ArrayList<String>(lines.size)

        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trim()
            if (index == 0) {
                val match = NANO_TARGET_LINE.matchEntire(trimmed)
                if (match != null) {
                    targetHint = match.groupValues[1].trim()
                    continue
                }
            }
            bodyLines += line
        }

        val resolved = targetHint
            ?.takeUnless { it.equals("NONE", ignoreCase = true) || it.isBlank() }
            ?.let { resolver.resolveFromText(it) }
            ?: fallbackHint

        val answer = bodyLines.joinToString("\n").trim().ifEmpty { rawText.trim() }
        val primary = resolved?.primary
        val followUps = buildDefaultFollowUps(primary?.name ?: resolved?.bodyPart?.label)

        return GeminiReply(
            answer = answer,
            primaryStructureId = primary?.id ?: -1,
            bodyPart = resolved?.bodyPart,
            relatedStructureIds = resolved?.related?.map { it.id } ?: emptyList(),
            followUpSuggestions = followUps,
            source = AiBackendSource.ON_DEVICE_NANO,
        )
    }

    /** Maps a Gemini `bodyPart` enum string to [BodyPart], or null for `"NONE"`. */
    fun parseBodyPart(raw: String): BodyPart? = when (raw.trim().uppercase()) {
        "UPPER_ARM" -> BodyPart.UPPER_ARM
        "FOREARM" -> BodyPart.FOREARM
        "HAND" -> BodyPart.HAND
        "THIGH" -> BodyPart.THIGH
        "CALF" -> BodyPart.CALF
        "FOOT" -> BodyPart.FOOT
        "TORSO" -> BodyPart.TORSO
        else -> null
    }

    /** Generates helpful follow-up expansion prompts tailored to a structure or region. */
    fun buildDefaultFollowUps(subject: String?): List<String> {
        val topic = subject?.takeIf { it.isNotBlank() } ?: "this anatomy"
        return listOf(
            "Expand on $topic attachments & movement",
            "Common injuries & clinical significance of $topic",
            "Which nearby structures work with $topic?",
        )
    }
}

/**
 * Orchestrates multi-turn Gemini AI anatomy Q&A with a three-tier free backend cascade:
 * 1. **Cloud Gemini Flash** via Google AI Studio REST API when an API key is available.
 * 2. **On-Device Gemini Nano** via ML Kit GenAI Prompt API (`AICore`) on supported devices.
 * 3. **Offline Anatomy Guide** built from the local catalog and spatial index if neither is available.
 */
class GeminiAnatomyService(
    private val context: Context,
    private val structureInfoList: List<StructureInfo>,
) {
    private val appContext = context.applicationContext
    private var nanoModel: GenerativeModel? = null

    /**
     * Sends a user question (plus prior chat history) to the best available Gemini backend and
     * returns both an educational explanation and structured 3D zoom target metadata.
     */
    suspend fun ask(
        question: String,
        history: List<ChatMessage>,
        spatialIndex: AnatomySpatialIndex?,
        selectedStructure: AnatomyStructureEntry?,
        onStatusUpdate: (String) -> Unit = {},
    ): GeminiReply {
        val resolver = spatialIndex?.let { AnatomyTargetResolver(it.entries) }
        val localHint = resolver?.resolveFromText(question)
        val apiKey = GeminiKeyStore.getApiKey(appContext)

        // Tier 1: Cloud Gemini Flash (if an API key is configured).
        if (apiKey.isNotEmpty()) {
            onStatusUpdate("Asking Gemini Flash…")
            val cloudResult = askCloudGemini(
                apiKey = apiKey,
                question = question,
                history = history,
                spatialIndex = spatialIndex,
                selectedStructure = selectedStructure,
            )
            if (cloudResult.reply != null) {
                return cloudResult.reply
            }
            if (cloudResult.authErrorMessage != null) {
                return buildAuthErrorReply(cloudResult.authErrorMessage, localHint)
            }
            Log.w(TAG, "Cloud Gemini unavailable (${cloudResult.errorMessage}), trying fallback")
        }

        // Tier 2: On-Device Gemini Nano via ML Kit GenAI Prompt API (zero API key required).
        if (resolver != null) {
            onStatusUpdate("Checking on-device Gemini Nano…")
            val nanoReply = askOnDeviceNano(
                question = question,
                history = history,
                resolver = resolver,
                localHint = localHint,
                selectedStructure = selectedStructure,
                onStatusUpdate = onStatusUpdate,
            )
            if (nanoReply != null) {
                return nanoReply
            }
        }

        // Tier 3: Local catalog fallback so the user still gets instant 3D zoom and info.
        return buildLocalCatalogFallback(
            question = question,
            localHint = localHint,
            selectedStructure = selectedStructure,
            hasApiKey = apiKey.isNotEmpty(),
        )
    }

    /** Releases on-device ML Kit GenAI resources when the host composable is disposed. */
    fun close() {
        try {
            nanoModel?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing ML Kit GenAI client", e)
        } finally {
            nanoModel = null
        }
    }

    private data class CloudAttempt(
        val reply: GeminiReply? = null,
        val authErrorMessage: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Calls the Gemini `generateContent` REST endpoint across a resilient Flash model list.
     * Requests structured JSON output so the 3D viewport zooms reliably even on indirect questions.
     */
    private suspend fun askCloudGemini(
        apiKey: String,
        question: String,
        history: List<ChatMessage>,
        spatialIndex: AnatomySpatialIndex?,
        selectedStructure: AnatomyStructureEntry?,
    ): CloudAttempt = withContext(Dispatchers.IO) {
        val payload = buildCloudRequestJson(
            question = question,
            history = history,
            catalog = spatialIndex?.compactCatalogForPrompt().orEmpty(),
            selectedStructure = selectedStructure,
        )

        var lastError = "Request failed"
        for (modelName in CLOUD_MODELS) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 35_000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    doOutput = true
                }

                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }

                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
                conn.disconnect()

                if (code in 200..299) {
                    val candidateText = extractCandidateText(body)
                    val parsed = candidateText?.let {
                        GeminiResponseParser.parseCloudJson(it, AiBackendSource.CLOUD_GEMINI)
                    }
                    if (parsed != null) {
                        return@withContext CloudAttempt(reply = parsed)
                    }
                    // If the model returned non-JSON text despite schema, surface it gracefully.
                    if (!candidateText.isNullOrBlank()) {
                        return@withContext CloudAttempt(
                            reply = GeminiReply(
                                answer = candidateText.trim(),
                                source = AiBackendSource.CLOUD_GEMINI,
                                followUpSuggestions = GeminiResponseParser.buildDefaultFollowUps(selectedStructure?.name),
                            )
                        )
                    }
                    lastError = "Empty response from $modelName"
                } else if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    // Model alias/version not available: try the next Flash model in the cascade.
                    lastError = "Model $modelName returned 404"
                    continue
                } else if (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) {
                    return@withContext CloudAttempt(
                        authErrorMessage = "Your Gemini API key was rejected (HTTP $code). Please verify or update it."
                    )
                } else {
                    lastError = "HTTP $code: ${body.take(200)}"
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        CloudAttempt(errorMessage = lastError)
    }

    /**
     * Constructs the `GenerateContentRequest` JSON payload with `system_instruction`, alternating
     * multi-turn `contents`, and a strict JSON `responseSchema`.
     */
    private fun buildCloudRequestJson(
        question: String,
        history: List<ChatMessage>,
        catalog: String,
        selectedStructure: AnatomyStructureEntry?,
    ): JSONObject {
        val selectedContext = selectedStructure?.let {
            "Currently highlighted in 3D view: id=${it.id} (${it.name}, ${it.layer.name}, region=${it.bodyPart.name})."
        } ?: "No structure is currently highlighted."

        val systemText = buildString {
            appendLine("You are AnatomyLens AI, an expert, friendly human-anatomy tutor built into a 3D AR anatomy viewer.")
            appendLine("Your job is to:")
            appendLine("1. Answer the user's anatomy question clearly, accurately, and engagingly (using **bold** for key terms and `- ` bullet points for structure/function/clinical highlights).")
            appendLine("2. Identify the single best 3D structure ID (`primaryStructureId`) from the catalog below to zoom the 3D camera onto—even for indirect, functional, or clinical questions (e.g. 'FOOSH wrist fracture' -> Scaphoid, 'heel cord' -> Calcaneal tendon). Use -1 only if the question is purely general/non-anatomical or asks about an entire body region without a specific structure.")
            appendLine("3. Choose `bodyPart` from: UPPER_ARM, FOREARM, HAND, THIGH, CALF, FOOT, TORSO, NONE.")
            appendLine("4. Provide up to 4 `relatedStructureIds` from the catalog so the user can tap chips to jump to related anatomy, and 2-3 concise `followUpSuggestions` to expand on the answer.")
            appendLine(selectedContext)
            if (catalog.isNotEmpty()) {
                append("Available 3D structure catalog (id:name): ")
                appendLine(catalog)
            }
        }

        // Build alternating user/model turns from the last 10 messages, always ending with the new user turn.
        val contentsArray = JSONArray()
        val recent = history.takeLast(10)
        var lastRole = ""
        for (msg in recent) {
            val role = if (msg.isUser) "user" else "model"
            if (role == lastRole) continue
            contentsArray.put(
                JSONObject().apply {
                    put("role", role)
                    put("parts", JSONArray().put(JSONObject().put("text", msg.text)))
                }
            )
            lastRole = role
        }
        // Append the current user question (avoiding consecutive "user" turns if already last).
        if (lastRole == "user" && contentsArray.length() > 0) {
            contentsArray.remove(contentsArray.length() - 1)
        }
        contentsArray.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", question)))
            }
        )

        val responseSchema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put(
                        "answer",
                        JSONObject()
                            .put("type", "STRING")
                            .put("description", "Clear anatomical explanation with **bold** key terms and `- ` bullet points."),
                    )
                    put(
                        "primaryStructureId",
                        JSONObject()
                            .put("type", "INTEGER")
                            .put("description", "Catalog structure ID to focus and zoom onto, or -1 if none."),
                    )
                    put(
                        "bodyPart",
                        JSONObject()
                            .put("type", "STRING")
                            .put("description", "One of UPPER_ARM, FOREARM, HAND, THIGH, CALF, FOOT, TORSO, NONE."),
                    )
                    put(
                        "relatedStructureIds",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("items", JSONObject().put("type", "INTEGER")),
                    )
                    put(
                        "followUpSuggestions",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("items", JSONObject().put("type", "STRING")),
                    )
                },
            )
            put(
                "required",
                JSONArray(listOf("answer", "primaryStructureId", "bodyPart", "relatedStructureIds", "followUpSuggestions")),
            )
        }

        return JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))),
            )
            put("contents", contentsArray)
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("responseSchema", responseSchema)
                },
            )
        }
    }

    /** Extracts the generated text string from the first candidate of a Gemini REST response. */
    private fun extractCandidateText(responseJson: String): String? {
        return try {
            val root = JSONObject(responseJson)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            if (parts.length() == 0) return null
            parts.getJSONObject(0).optString("text", "").takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Attempts generation using On-Device Gemini Nano via ML Kit GenAI Prompt API (`AICore`).
     * Automatically triggers model download if [FeatureStatus.DOWNLOADABLE]. Returns null cleanly
     * on devices or emulators where AICore / Gemini Nano is unsupported.
     */
    private suspend fun askOnDeviceNano(
        question: String,
        history: List<ChatMessage>,
        resolver: AnatomyTargetResolver,
        localHint: ResolvedAnatomyTarget?,
        selectedStructure: AnatomyStructureEntry?,
        onStatusUpdate: (String) -> Unit,
    ): GeminiReply? {
        return try {
            val client = nanoModel ?: Generation.getClient().also { nanoModel = it }
            var status = client.checkStatus()

            if (status == FeatureStatus.DOWNLOADABLE) {
                onStatusUpdate("Downloading on-device Gemini Nano…")
                client.download().collect { dl ->
                    when (dl) {
                        is DownloadStatus.DownloadStarted -> onStatusUpdate("Downloading Gemini Nano…")
                        is DownloadStatus.DownloadProgress -> onStatusUpdate("Downloading Gemini Nano…")
                        is DownloadStatus.DownloadCompleted -> status = FeatureStatus.AVAILABLE
                        else -> {}
                    }
                }
                status = client.checkStatus()
            }

            if (status != FeatureStatus.AVAILABLE) {
                return null
            }

            onStatusUpdate("Generating with Gemini Nano…")
            val focusHintName = localHint?.primary?.name
                ?: selectedStructure?.name
                ?: localHint?.bodyPart?.label
                ?: "NONE"
            val recentTurn = history.takeLast(2).joinToString("\n") {
                val who = if (it.isUser) "Student" else "Tutor"
                "$who: ${it.text.take(220)}"
            }
            val prompt = buildString {
                appendLine("You are AnatomyLens AI Tutor. Answer clearly using **bold** terms and bullet points (`- `).")
                appendLine("Line 1 MUST be exactly: ANATOMY_TARGET: <exact structure or body region name, or NONE>")
                appendLine("Possible target hint: $focusHintName")
                if (recentTurn.isNotEmpty()) {
                    appendLine("Recent conversation:")
                    appendLine(recentTurn)
                }
                append("Student question: ")
                append(question)
            }

            val response = client.generateContent(prompt)
            val text = response.candidates.firstOrNull()?.text?.trim()
            if (text.isNullOrEmpty()) return null
            GeminiResponseParser.parseNanoResponse(text, resolver, localHint)
        } catch (t: Throwable) {
            Log.i(TAG, "On-device Gemini Nano unavailable on this device: ${t.message}")
            null
        }
    }

    /** Builds a helpful reply when an invalid Cloud API key fails authentication. */
    private fun buildAuthErrorReply(message: String, localHint: ResolvedAnatomyTarget?): GeminiReply {
        val primary = localHint?.primary
        return GeminiReply(
            answer = "$message\n\n- Tap the **Key** icon above to update your free Google AI Studio key, or clear it to use on-device mode.",
            primaryStructureId = primary?.id ?: -1,
            bodyPart = localHint?.bodyPart,
            relatedStructureIds = localHint?.related?.map { it.id } ?: emptyList(),
            followUpSuggestions = GeminiResponseParser.buildDefaultFollowUps(primary?.name),
            source = AiBackendSource.LOCAL_CATALOG,
            needsApiKeyHint = true,
        )
    }

    /**
     * Offline fallback when neither a Cloud Gemini API key nor On-Device Gemini Nano is available.
     * Still resolves the requested anatomy to zoom the 3D view and surfaces local catalog facts.
     */
    private fun buildLocalCatalogFallback(
        question: String,
        localHint: ResolvedAnatomyTarget?,
        selectedStructure: AnatomyStructureEntry?,
        hasApiKey: Boolean,
    ): GeminiReply {
        val entry = localHint?.primary ?: selectedStructure
        val info = entry?.let { e -> structureInfoList.find { it.id == e.id } }
        val part = entry?.bodyPart ?: localHint?.bodyPart

        val answer = buildString {
            if (entry != null) {
                val layerLabel = when (entry.layer) {
                    Layer.BONE -> "Bone"
                    Layer.MUSCLE -> "Muscle"
                    Layer.TENDON -> "Tendon / Ligament"
                }
                appendLine("Focused the 3D view on **${entry.name}** ($layerLabel in **${entry.bodyPart.label}**).")
                if (info != null && info.description.isNotBlank()) {
                    appendLine()
                    appendLine(info.description)
                } else {
                    appendLine()
                    appendLine("- **Tissue type:** $layerLabel")
                    appendLine("- **Region:** ${entry.bodyPart.label}")
                }
            } else if (part != null) {
                appendLine("Zoomed into the **${part.label}** region (${part.proximal} to ${part.distal}).")
                appendLine("- Tap any structure chip below or tap directly on the 3D model to inspect individual bones, muscles, and tendons.")
            } else {
                appendLine("I could not match a specific structure in \"$question\" offline.")
            }
            if (!hasApiKey) {
                appendLine()
                append("Add a free **Google AI Studio** key (no credit card needed) to unlock full conversational Gemini AI explanations and follow-up answers.")
            }
        }

        return GeminiReply(
            answer = answer,
            primaryStructureId = entry?.id ?: -1,
            bodyPart = part,
            relatedStructureIds = localHint?.related?.map { it.id } ?: emptyList(),
            followUpSuggestions = if (hasApiKey) {
                GeminiResponseParser.buildDefaultFollowUps(entry?.name ?: part?.label)
            } else {
                emptyList()
            },
            source = AiBackendSource.LOCAL_CATALOG,
            needsApiKeyHint = !hasApiKey,
        )
    }

    companion object {
        private const val TAG = "GeminiAnatomyService"

        /** Ordered list of Gemini Flash models; cascades if an older/newer alias returns 404. */
        private val CLOUD_MODELS = listOf(
            "gemini-flash-latest",
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash",
        )
    }
}
