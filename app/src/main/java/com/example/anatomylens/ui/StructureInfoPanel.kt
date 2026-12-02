package com.example.anatomylens.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.StructureInfo

/**
 * Bottom sheet panel that displays detailed information about a selected anatomy structure,
 * including an optional action to ask Gemini AI for a detailed explanation and 3D focus.
 */
@Composable
fun StructureInfoPanel(
    structure: StructureInfo,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onAskGemini: ((StructureInfo) -> Unit)? = null,
) {
    val context = LocalContext.current
    
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(16.dp)
    ) {
        // Header with close button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = "Structure Info",
                    tint = when (structure.layer) {
                        Layer.BONE -> Color(0xFFFFFFFF)
                        Layer.MUSCLE -> Color(0xFFFF7043)
                        Layer.TENDON -> Color(0xFFE0E0E0)
                    },
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text(
                    text = structure.name,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
        
        Spacer(modifier = Modifier.height(12.dp))
        
        // Layer badge
        val layerColor = when (structure.layer) {
            Layer.BONE -> Color(0xFF90CAF9)
            Layer.MUSCLE -> Color(0xFFFFAB91)
            Layer.TENDON -> Color(0xFFE0E0E0)
        }
        val layerText = when (structure.layer) {
            Layer.BONE -> "Bone"
            Layer.MUSCLE -> "Muscle"
            Layer.TENDON -> "Tendon"
        }
        
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(layerColor)
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .align(Alignment.Start)
        ) {
            Text(
                text = layerText,
                style = MaterialTheme.typography.labelSmall,
                color = Color.Black
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        // Description
        if (structure.description.isNotEmpty()) {
            Text(
                text = structure.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
        
        // Category
        if (structure.category.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Category:",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text(
                    text = structure.category,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
        
        Divider(
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f),
            modifier = Modifier.fillMaxWidth()
        )
        
        Spacer(modifier = Modifier.height(12.dp))

        // Ask Gemini AI button: opens the chat tutor pre-populated with this structure.
        if (onAskGemini != null) {
            Button(
                onClick = { onAskGemini(structure) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = "Ask Gemini AI",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text("Ask Gemini AI about this")
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Wikipedia button
        if (!structure.wikipediaUrl.isNullOrEmpty()) {
            Button(
                onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(structure.wikipediaUrl))
                    context.startActivity(intent)
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                Icon(
                    imageVector = Icons.Default.OpenInNew,
                    contentDescription = "Open Wikipedia",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text("Learn more on Wikipedia")
            }
        }
    }
}

/**
 * Simplified structure info for preview purposes.
 */
private val previewStructure = StructureInfo(
    id = 0,
    name = "Biceps Brachii",
    layer = Layer.MUSCLE,
    description = "The biceps brachii is a two-headed muscle that lies on the upper arm between the shoulder and the elbow. It functions to flex and supinate the forearm.",
    wikipediaUrl = "https://en.wikipedia.org/wiki/Biceps_brachii_muscle",
    category = "Upper Arm"
)

@Preview(showBackground = true)
@Composable
private fun StructureInfoPanelPreview() {
    MaterialTheme {
        StructureInfoPanel(
            structure = previewStructure,
            onDismiss = {},
            modifier = Modifier.fillMaxWidth()
        )
    }
}
