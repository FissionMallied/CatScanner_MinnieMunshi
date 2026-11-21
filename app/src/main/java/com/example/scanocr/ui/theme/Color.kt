package com.example.scanocr.ui.theme // Declare Compose UI theme package

import androidx.compose.ui.graphics.Color // Import Compose Color value class for ARGB palette definitions

// =========================================================================
// DARK BROWN & GLASS ACCENT PALETTE
// Rich Espresso, Warm Dark Mocha, Roasted Coffee, Caramel Gold & Frosted Glass
// =========================================================================

// Deep backgrounds & surfaces
val DarkBrown900 = Color(0xFF120E0C) // Deepest dark roasted coffee primary background color
val DarkBrown850 = Color(0xFF1A1411) // Dark mocha primary surface color
val DarkBrown800 = Color(0xFF231B17) // Warm dark brown container and surface variant color
val DarkBrown700 = Color(0xFF30251F) // Elevated card, button, and filter chip surface color
val DarkBrown600 = Color(0xFF42342C) // Subtle divider line and control outline color

// Warm Amber & Caramel Accents
val CaramelAccent = Color(0xFFE0A96D) // Primary warm caramel gold accent for active actions and highlights
val CaramelLight = Color(0xFFF2D1AE) // Light cream caramel tint for badges and container foregrounds
val BronzeAccent = Color(0xFFC68B59) // Secondary warm bronze accent for supporting interactive controls
val CinnamonAccent = Color(0xFFA86A3D) // Tertiary roasted cinnamon accent tone

// Text colors
val WarmOffWhite = Color(0xFFF9F5F0) // High-contrast warm off-white color for primary headings and body text
val WarmMutedWhite = Color(0xFFD4C7BC) // Soft warm beige-white color for secondary body text and labels
val WarmSubtle = Color(0xFFA6978C) // Muted espresso-taupe color for captions, hints, and inactive icons

// Glassmorphism Accents & Translucencies
val DarkGlassBg = Color(0xA61D1613) // 65% opacity dark espresso translucent glass background
val DarkGlassCardBg = Color(0xB8251D18) // 72% opacity warm mocha frosted card glass background
val DarkGlassBarBg = Color(0xCC1A1310) // 80% opacity top and bottom navigation bar glass background
val GlassBorder = Color(0x33E0A96D) // 20% opacity warm caramel frosted glass border stroke
val GlassBorderSpecular = Color(0x38FFFFFF) // 22% opacity white specular rim highlight for glass panels
val GlassSurfaceHighlight = Color(0x1AFFFFFF) // 10% opacity soft white inner sheen for frosted surfaces
