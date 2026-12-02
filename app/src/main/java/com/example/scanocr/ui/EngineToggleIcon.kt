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
import androidx.compose.ui.semantics.Role // Mark the pill as a switch for accessibility services
import androidx.compose.ui.semantics.contentDescription // Provide TalkBack description
import androidx.compose.ui.semantics.role // Expose semantic role
import androidx.compose.ui.semantics.semantics // Attach semantics to the pill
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
    val accentColor = when (engineMode) {
        ProcessingEngine.AI -> CaramelAccent
        ProcessingEngine.TESSERACT -> Color(0xFF4DD0E1) // Crisp cyan/teal for Pure Tesseract + Leptonica + DocLayout-YOLO
        ProcessingEngine.ML_KIT -> Color(0xFF81C784) // Soft green for Hybrid ML Kit + Tesseract
    }

    val animatedBorderColor by animateColorAsState( // Smoothly animate pill border color when cycling modes
        targetValue = when (engineMode) {
            ProcessingEngine.AI -> CaramelAccent
            ProcessingEngine.TESSERACT -> Color(0xFF4DD0E1)
            ProcessingEngine.ML_KIT -> WarmMutedWhite.copy(alpha = 0.45f)
        },
        animationSpec = tween(durationMillis = 250),
        label = "border_color"
    )

    val animatedTextColor by animateColorAsState( // Smoothly animate icon and label text color when cycling modes
        targetValue = when (engineMode) {
            ProcessingEngine.AI -> CaramelAccent
            ProcessingEngine.TESSERACT -> Color(0xFF80DEEA)
            ProcessingEngine.ML_KIT -> WarmOffWhite
        },
        animationSpec = tween(durationMillis = 250),
        label = "text_color"
    )

    Surface( // Render frosted dark-brown glass pill surface container
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .heightIn(min = 36.dp)
            .semantics {
                contentDescription = "Processing engine: ${engineMode.displayLabel}. Tap to cycle engine mode, long press for model settings"
                role = Role.Switch
            }
            .combinedClickable(
                onClick = onToggle,
                onLongClick = onOpenModelSettings
            ),
        shape = RoundedCornerShape(20.dp),
        color = DarkGlassBarBg,
        border = BorderStroke(1.2.dp, animatedBorderColor),
        tonalElevation = 6.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = engineMode.glyph,
                color = animatedTextColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = engineMode.shortBadge,
                color = animatedTextColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp
            )

            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accentColor)
            )
        }
    }
} // End of EngineToggleIcon composable
