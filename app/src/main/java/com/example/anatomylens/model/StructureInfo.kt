package com.example.anatomylens.model

import android.content.Context
import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.model.Layer

/**
 * Enhanced structure information with metadata for display.
 */
data class StructureInfo(
    val id: Int,
    val name: String,
    val layer: Layer,
    val description: String = "",
    val wikipediaUrl: String? = null,
    val category: String = "",
    val isVisible: Boolean = true
)

/**
 * Loads structure information from the model.json file.
 * Extends the basic structure names with descriptions and metadata.
 */
fun loadStructureInfo(context: Context): List<StructureInfo> = try {
    val json = org.json.JSONObject(context.assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
    val arr = json.getJSONArray("structures")
    
    List(arr.length()) { i ->
        val obj = arr.getJSONObject(i)
        // Strip only whole side words ("right"/"left") so capital R/L inside names stays intact.
        val name = obj.getString("name")
            .replace(SIDE_WORD_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .replaceFirstChar { it.uppercase() }

        // model.json stores tissue type in numeric "kind" (0 = bone, 1 = muscle, 2 = tendon);
        // fall back to optional string "layer" only when "kind" is absent.
        val kind = obj.optInt("kind", -1)
        val layer = when (kind) {
            0 -> Layer.BONE
            1 -> Layer.MUSCLE
            2 -> Layer.TENDON
            else -> {
                val layerStr = obj.optString("layer", "").lowercase()
                when {
                    layerStr.contains("bone") -> Layer.BONE
                    layerStr.contains("muscle") -> Layer.MUSCLE
                    layerStr.contains("tendon") -> Layer.TENDON
                    else -> Layer.MUSCLE
                }
            }
        }
        
        val description = obj.optString("description", "")
        val wikipediaUrl = obj.optString("wikipedia", "")
        val category = obj.optString("category", "")
        
        StructureInfo(
            id = i,
            name = name,
            layer = layer,
            description = description,
            wikipediaUrl = wikipediaUrl.takeIf { it.isNotEmpty() },
            category = category
        )
    }
} catch (e: Exception) {
    // Fallback to empty list if file can't be read
    emptyList()
}

/** Word-boundary regex matching side prefixes/suffixes so mirrored names stay clean. */
private val SIDE_WORD_REGEX = Regex("\\b(right|left)\\b", RegexOption.IGNORE_CASE)

/** Collapses repeated whitespace left after removing side words. */
private val MULTI_SPACE_REGEX = Regex("\\s+")

/**
 * Gets a specific structure info by ID.
 */
fun getStructureInfoById(infoList: List<StructureInfo>, id: Int): StructureInfo? {
    return infoList.find { it.id == id }
}

/**
 * Gets structures filtered by layer.
 */
fun getStructuresByLayer(infoList: List<StructureInfo>, layer: Layer): List<StructureInfo> {
    return infoList.filter { it.layer == layer }
}

/**
 * Gets structures filtered by category.
 */
fun getStructuresByCategory(infoList: List<StructureInfo>, category: String): List<StructureInfo> {
    return infoList.filter { it.category.equals(category, ignoreCase = true) }
}

/**
 * Searches structures by name (case-insensitive).
 */
fun searchStructures(infoList: List<StructureInfo>, query: String): List<StructureInfo> {
    return infoList.filter { 
        it.name.contains(query, ignoreCase = true) || 
        it.description.contains(query, ignoreCase = true)
    }
}
