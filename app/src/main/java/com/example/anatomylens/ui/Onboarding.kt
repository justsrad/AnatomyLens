package com.example.anatomylens.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

/**
 * Onboarding screen that shows on first app launch.
 * Introduces users to the app's main features.
 */
@Composable
fun OnboardingScreen(onDismiss: () -> Unit) {
    var currentStep by remember { mutableStateOf(0) }
    
    val steps = listOf(
        OnboardingStep(
            title = "Welcome to AnatomyLens",
            description = "Point your camera at a body part to see detailed anatomy overlays in real-time.",
            icon = null
        ),
        OnboardingStep(
            title = "Auto-Tracking",
            description = "The app automatically detects and tracks body parts. Show your hand, arm, or leg to the camera.",
            icon = null
        ),
        OnboardingStep(
            title = "3D View",
            description = "Toggle 3D mode to see anatomy from any angle. Use Filament for high-quality rendering.",
            icon = null
        ),
        OnboardingStep(
            title = "Explore Layers",
            description = "Tap the filter chips to show/hide bones, muscles, tendons, and labels.",
            icon = null
        ),
        OnboardingStep(
            title = "Manual Mode",
            description = "If tracking fails, switch to manual mode and position the anatomy guide yourself.",
            icon = null
        ),
        OnboardingStep(
            title = "Tap to Learn",
            description = "Tap on any anatomy structure to see its name and learn more.",
            icon = null
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Step indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                steps.forEachIndexed { index, _ ->
                    Box(
                        modifier = Modifier
                            .padding(4.dp)
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(
                                if (index == currentStep) 
                                    MaterialTheme.colorScheme.primary
                                else if (index < currentStep)
                                    MaterialTheme.colorScheme.primaryContainer
                                else
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                            )
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(48.dp))
            
            // Step content
            val step = steps[currentStep]
            Text(
                text = step.title,
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = step.description,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            
            Spacer(modifier = Modifier.height(48.dp))
            
            // Preview image placeholder
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .aspectRatio(1f)
                    .background(Color.LightGray.copy(alpha = 0.3f))
            )
            
            Spacer(modifier = Modifier.height(48.dp))
            
            // Navigation buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (currentStep > 0) {
                    Button(
                        onClick = { currentStep-- },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Back")
                    }
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
                
                Spacer(modifier = Modifier.width(16.dp))
                
                Button(
                    onClick = {
                        if (currentStep < steps.size - 1) {
                            currentStep++
                        } else {
                            onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (currentStep < steps.size - 1) "Next" else "Get Started")
                }
            }
            
            // Skip option
            if (currentStep < steps.size - 1) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.padding(top = 16.dp)
                ) {
                    Text("Skip", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        }
    }
}

/**
 * Simple onboarding step data class.
 */
data class OnboardingStep(
    val title: String,
    val description: String,
    val icon: Int?
)

@Preview(showBackground = true)
@Composable
private fun OnboardingPreview() {
    MaterialTheme {
        OnboardingScreen(onDismiss = {})
    }
}
