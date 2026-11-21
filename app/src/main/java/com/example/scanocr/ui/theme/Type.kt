package com.example.scanocr.ui.theme // Declare Compose UI theme package

import androidx.compose.material3.Typography // Import Material3 Typography configuration holder
import androidx.compose.ui.text.TextStyle // Import TextStyle for font size, weight, and spacing definitions
import androidx.compose.ui.text.font.FontFamily // Import FontFamily for system sans-serif typeface selection
import androidx.compose.ui.text.font.FontWeight // Import FontWeight for typographic weight specification
import androidx.compose.ui.unit.sp // Import scalable pixel (sp) extension for accessible font sizing

// Material3 typography scale configured for crisp readability across Latin and Indic scripts
val Typography = Typography( // Instantiate app-wide Material3 Typography specification
    bodyLarge = TextStyle( // Configure default large body text style used across screens
        fontFamily = FontFamily.Default, // Use platform default font family supporting Latin and Devanagari
        fontWeight = FontWeight.Normal, // Use regular 400 font weight for comfortable reading
        fontSize = 16.sp, // Set base body text size to 16 scalable pixels
        lineHeight = 24.sp, // Set generous 24sp line height so Devanagari matras never clip vertically
        letterSpacing = 0.5.sp // Apply 0.5sp letter spacing for clean character separation
    ) // Close bodyLarge TextStyle
) // Close Typography declaration
