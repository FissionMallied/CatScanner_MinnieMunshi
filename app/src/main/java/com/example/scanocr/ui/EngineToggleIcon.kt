package com.example.scanocr.ui // Declare UI package for ScanOCR Jetpack Compose components

import androidx.compose.animation.animateColorAsState // Animate color transitions smoothly between engine states
import androidx.compose.animation.core.tween // Configure duration-based tween animation timing
import androidx.compose.foundation.BorderStroke // Define border thickness and color for glass pill surface
import androidx.compose.foundation.ExperimentalFoundationApi // Opt-in annotation for combined click and long-click gestures
import androidx.compose.foundation.background // Paint solid background color onto indicator dot
import androidx.compose.foundation.combinedClickable // Handle tap to toggle engine and long-press to open model settings
import androidx.compose.foundation.layout.* // Provide Row, Box, padding, size, and arrangement modifiers
import androidx.compose.foundation.shape.CircleShape // Clip status indicator dot into a circle
import androidx.compose.foundation.shape.RoundedCornerShape // Round outer pill container corners
import androidx.compose.material3.* // Provide Material 3 Surface and Text components
import androidx.compose.runtime.* // Provide Composable annotation and delegated state reading
import androidx.compose.ui.Alignment // Align icon, text label, and dot vertically inside Row
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip touch ripple and background to pill and circle shapes
import androidx.compose.ui.graphics.Color // Represent ARGB colors such as the ML Kit green indicator dot
import androidx.compose.ui.text.font.FontWeight // Specify Bold and ExtraBold typography weights
import androidx.compose.ui.unit.dp // Define density-independent pixel dimensions
import androidx.compose.ui.unit.sp // Define scale-independent pixel font sizes
import com.example.scanocr.ai.ProcessingEngine // Enum distinguishing on-device AI vs Google ML Kit engine modes
import com.example.scanocr.ui.theme.* // Import dark brown, caramel accent, and frosted glass theme palette

/**
 * Simple, elegant icon button for toggling between on-device <2 GB Vision AI
 * (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B) and fast Google ML Kit.
 * Changes dynamically from "✦ AI" to "⚡ ML" when touched.
 * Long press opens the AI Model Hub settings and download dialog.
 */
@OptIn(ExperimentalFoundationApi::class) // Opt into ExperimentalFoundationApi required by combinedClickable
@Composable // Mark function as a Jetpack Compose UI component
fun EngineToggleIcon( // Define reusable AI/ML processing engine toggle pill composable
    engineMode: ProcessingEngine, // Current active OCR/translation processing engine mode
    onToggle: () -> Unit, // Callback invoked on single tap to switch between AI and ML Kit
    onOpenModelSettings: (() -> Unit)? = null, // Optional callback invoked on long-press to open AI Model Hub
    modifier: Modifier = Modifier // Optional external Modifier for layout positioning and padding
) { // Begin EngineToggleIcon composable body
    val isAi = engineMode == ProcessingEngine.AI // Check whether the on-device AI engine is currently active

    val animatedBorderColor by animateColorAsState( // Smoothly animate pill border color when toggling modes
        targetValue = if (isAi) CaramelAccent else WarmMutedWhite.copy(alpha = 0.4f), // Highlight caramel border in AI mode or subtle white in ML mode
        animationSpec = tween(durationMillis = 250), // Transition border color over 250 milliseconds
        label = "border_color" // Provide Compose animation inspector label for border color
    ) // End of animatedBorderColor state declaration

    val animatedTextColor by animateColorAsState( // Smoothly animate icon and label text color when toggling modes
        targetValue = if (isAi) CaramelAccent else WarmOffWhite, // Tint text warm caramel in AI mode or off-white in ML mode
        animationSpec = tween(durationMillis = 250), // Transition text color over 250 milliseconds
        label = "text_color" // Provide Compose animation inspector label for text color
    ) // End of animatedTextColor state declaration

    Surface( // Render frosted dark-brown glass pill surface container
        modifier = modifier // Start from caller-supplied modifier chain
            .clip(RoundedCornerShape(20.dp)) // Clip touch ripple strictly within 20dp rounded pill bounds
            .combinedClickable( // Attach combined single-tap and long-press gesture handler
                onClick = onToggle, // Toggle between AI and ML Kit on normal tap
                onLongClick = onOpenModelSettings // Open AI Model Hub setup dialog on long press
            ), // End of combinedClickable modifier
        shape = RoundedCornerShape(20.dp), // Shape surface container with 20dp rounded pill corners
        color = DarkGlassBarBg, // Fill pill background with translucent dark brown glass color
        border = BorderStroke(1.2.dp, animatedBorderColor), // Draw 1.2dp animated border stroke around pill
        tonalElevation = 6.dp // Apply subtle Material 3 tonal elevation depth
    ) { // Begin Surface content lambda
        Row( // Arrange engine glyph, mode text, and active dot horizontally
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp), // Apply compact inner pill padding
            verticalAlignment = Alignment.CenterVertically, // Center glyph, label, and dot vertically
            horizontalArrangement = Arrangement.spacedBy(4.dp) // Space horizontal elements 4dp apart
        ) { // Begin Row content scope
            // Render dynamic sparkle glyph for AI or lightning bolt glyph for ML Kit
            Text( // Display engine symbol glyph
                text = if (isAi) "✦" else "⚡", // Show star sparkle when AI is active or lightning bolt for ML Kit
                color = animatedTextColor, // Apply animated caramel or off-white tint
                fontSize = 13.sp, // Set compact 13sp glyph size
                fontWeight = FontWeight.Bold // Render symbol with bold weight for clarity
            ) // End of symbol Text composable

            // Render short uppercase engine label ("AI" or "ML")
            Text( // Display active engine mode text badge
                text = if (isAi) "AI" else "ML", // Switch label text between AI and ML
                color = animatedTextColor, // Synchronize label tint with animated text color
                fontSize = 12.sp, // Set readable 12sp badge font size
                fontWeight = FontWeight.ExtraBold, // Emphasize mode badge with extra-bold weight
                letterSpacing = 0.5.sp // Add slight letter spacing for crisp uppercase legibility
            ) // End of label Text composable

            // Render small circular status indicator dot
            Box( // Draw colored status dot on right edge of pill
                modifier = Modifier // Configure indicator dot dimensions and fill
                    .size(6.dp) // Size status dot to 6x6 dp
                    .clip(CircleShape) // Clip dot bounds to a perfect circle
                    .background(if (isAi) CaramelAccent else Color(0xFF81C784)) // Fill caramel for AI or soft green for ML Kit
            ) // End of indicator dot Box
        } // End of inner Row layout
    } // End of pill Surface container
} // End of EngineToggleIcon composable
