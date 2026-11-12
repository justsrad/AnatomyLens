package com.example.anatomylens

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.anatomylens.ui.AnatomyScreen
import com.example.anatomylens.ui.theme.AnatomyLensTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            // The UI sits on a camera feed, so it is always dark.
            AnatomyLensTheme(darkTheme = true, dynamicColor = false) {
                AnatomyScreen()
            }
        }
    }
}
