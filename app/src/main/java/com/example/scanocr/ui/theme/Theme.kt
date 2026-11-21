package com.example.scanocr.ui.theme // Declare Compose UI theme package

import android.app.Activity // Import Activity to configure window status and navigation bar colors
import androidx.compose.material3.MaterialTheme // Import MaterialTheme root styling provider
import androidx.compose.material3.darkColorScheme // Import Material3 darkColorScheme builder
import androidx.compose.runtime.Composable // Import Composable annotation for UI theme wrapper
import androidx.compose.runtime.SideEffect // Import SideEffect to synchronize system bars after composition
import androidx.compose.ui.graphics.Color // Import Compose Color for custom contrast shades
import androidx.compose.ui.graphics.toArgb // Import toArgb extension to convert Compose Color to Android int
import androidx.compose.ui.platform.LocalView // Import LocalView composition local to access window decor view
import androidx.core.view.WindowCompat // Import WindowCompat to control system bar icon contrast

/**
 * Rich Dark Brown & Glass Accent Material3 Color Scheme.
 * Custom crafted with deep roasted coffee, dark mocha, and caramel bronze tones.
 */
private val DarkBrownColorScheme = darkColorScheme( // Pre-build immutable dark brown Material3 color palette
    primary = CaramelAccent, // Set warm caramel gold as primary interactive brand color
    onPrimary = Color(0xFF24150D), // Set deep espresso text/icon color atop primary caramel buttons
    primaryContainer = Color(0xFF443023), // Set rich roasted mocha background for primary containers
    onPrimaryContainer = CaramelLight, // Set light cream caramel foreground atop primary containers
    secondary = BronzeAccent, // Set warm bronze as secondary accent color
    onSecondary = Color(0xFF1F120A), // Set dark espresso foreground atop secondary controls
    secondaryContainer = Color(0xFF35251C), // Set medium mocha surface for secondary chips and pills
    onSecondaryContainer = WarmOffWhite, // Set high-contrast warm white foreground on secondary containers
    tertiary = CinnamonAccent, // Set cinnamon tone as tertiary highlight color
    onTertiary = Color.White, // Set pure white foreground atop tertiary elements
    tertiaryContainer = Color(0xFF3D2719), // Set warm cinnamon-brown container background
    onTertiaryContainer = WarmOffWhite, // Set warm off-white text on tertiary containers
    background = DarkBrown900, // Set deepest roasted coffee shade as root window background
    onBackground = WarmOffWhite, // Set warm off-white as default text color on background
    surface = DarkBrown850, // Set dark mocha shade for sheets, dialogs, and bars
    onSurface = WarmOffWhite, // Set warm off-white text/icons on standard surfaces
    surfaceVariant = DarkBrown800, // Set warm dark brown for cards and elevated input fields
    onSurfaceVariant = WarmMutedWhite, // Set muted warm beige for secondary labels on surface variants
    outline = DarkBrown600, // Set subtle coffee-brown stroke for borders and dividers
    outlineVariant = GlassBorder, // Set translucent caramel tint for frosted glass borders
    error = Color(0xFFE57373), // Set soft coral red for error states and destructive actions
    onError = Color(0xFF370B0B) // Set deep burgundy foreground atop error surfaces
) // Close darkColorScheme definition

// Pre-compute packed ARGB integer once at class initialization to avoid repeated per-frame conversions
private val SystemBarDarkBrownArgb = DarkBrown900.toArgb() // Cache 32-bit ARGB int for DarkBrown900

@Composable // Mark ScanOCRTheme as a Jetpack Compose UI function
fun ScanOCRTheme( // Define root application theme composable
    darkTheme: Boolean = true, // Retain darkTheme parameter defaulting to true for dark-first scanner UI
    content: @Composable () -> Unit // Accept child UI composable hierarchy to style
) { // Open ScanOCRTheme body
    val colorScheme = if (darkTheme) DarkBrownColorScheme else DarkBrownColorScheme // Enforce cohesive Dark Brown palette across modes
    val view = LocalView.current // Obtain current Android View hosting the Compose hierarchy
    if (!view.isInEditMode) { // Skip window manipulation when rendering inside Android Studio Layout Preview
        SideEffect { // Run system window bar updates safely on main thread after successful composition
            val window = (view.context as? Activity)?.window // Safely unwrap enclosing Activity Window reference
            if (window != null) { // Proceed only when hosted inside a valid Activity Window
                @Suppress("DEPRECATION") // Suppress statusBarColor deprecation warning on Android 15+
                window.statusBarColor = SystemBarDarkBrownArgb // Paint top status bar with cached DarkBrown900 int
                @Suppress("DEPRECATION") // Suppress navigationBarColor deprecation warning on Android 15+
                window.navigationBarColor = SystemBarDarkBrownArgb // Paint bottom nav bar with cached DarkBrown900 int
                val insetsController = WindowCompat.getInsetsController(window, view) // Fetch insets controller once instead of twice
                insetsController.isAppearanceLightStatusBars = false // Render light/white status bar icons on dark brown bar
                insetsController.isAppearanceLightNavigationBars = false // Render light/white nav bar icons on dark brown bar
            } // Close window null-check
        } // Close SideEffect block
    } // Close preview edit-mode guard

    MaterialTheme( // Apply Material3 design tokens down the composition tree
        colorScheme = colorScheme, // Provide the Dark Brown & Glass color scheme
        typography = Typography, // Provide the multi-script friendly typography scale
        content = content // Render child application screens inside the themed context
    ) // Close MaterialTheme call
} // Close ScanOCRTheme function
