plugins { // Declare Gradle plugins applied to the Android application module
    alias(libs.plugins.android.application) // Apply Android Application plugin from version catalog
    alias(libs.plugins.kotlin.compose) // Apply Kotlin Compose compiler plugin from version catalog
} // End of plugins configuration block

android { // Configure Android build settings for the ScanOCR module
    namespace = "com.example.scanocr" // Define unique Kotlin/R class namespace for the app
    compileSdk = 37 // Compile against Android API 37 SDK platform headers

    defaultConfig { // Define baseline application properties across all build variants
        applicationId = "com.example.scanocr" // Set unique Play Store / package manager application ID
        minSdk = 26 // Support devices running Android 8.0 (API 26) and higher (required by Apache POI)
        targetSdk = 33 // Target Android 13 (API 33) runtime permissions and storage behavior
        versionCode = 1 // Set integer internal version code for package upgrades
        versionName = "1.0" // Set user-visible semantic version string

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" // Configure JUnit4 runner for instrumented device tests

        val targetAbiProp = providers.gradleProperty("scanocr.targetAbi").orNull // Optional single-ABI filter for fast device/emulator builds
        if (!targetAbiProp.isNullOrBlank()) {
            ndk {
                abiFilters += targetAbiProp.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
    } // End of defaultConfig block

    buildTypes { // Configure build variant types (debug and release)
        release { // Configure production release build settings
            isMinifyEnabled = false // Keep symbol names intact for reflection used by POI, iText7, and ONNX/LiteRT
        } // End of release buildType block
    } // End of buildTypes block

    compileOptions { // Configure Java bytecode source and target compatibility
        sourceCompatibility = JavaVersion.VERSION_11 // Enable Java 11 language syntax features
        targetCompatibility = JavaVersion.VERSION_11 // Emit Java 11 compatible JVM bytecode
    } // End of compileOptions block

    testOptions { // Configure unit test options for host JVM test runner
        unitTests.isReturnDefaultValues = true // Return default values for unmocked Android platform methods on JVM
    } // End of testOptions block

    buildFeatures { // Toggle optional Android build system features
        compose = true // Enable Jetpack Compose UI compiler and runtime integration
    } // End of buildFeatures block

    androidResources { // Configure AAPT2 asset packaging rules
        noCompress += listOf("task", "bin", "model", "pb", "tflite", "onnx", "litertlm", "gguf") // Prevent compression of memory-mapped AI model files
    } // End of androidResources block

    packaging { // Configure APK/AAB archive merge and duplicate exclusion rules
        resources { // Specify Java resource conflict exclusions from third-party JARs
            excludes += setOf("META-INF/versions/**", "module-info.class") // Exclude multi-release JAR descriptors conflicting on Android
            excludes += setOf( // Exclude redundant license and notice metadata files from POI and iText
                "META-INF/DEPENDENCIES", // Exclude Maven dependency manifest files
                "META-INF/LICENSE", // Exclude plain LICENSE text files
                "META-INF/LICENSE.txt", // Exclude uppercase LICENSE.txt files
                "META-INF/license.txt", // Exclude lowercase license.txt files
                "META-INF/NOTICE", // Exclude plain NOTICE text files
                "META-INF/NOTICE.txt", // Exclude uppercase NOTICE.txt files
                "META-INF/notice.txt", // Exclude lowercase notice.txt files
                "META-INF/ASL2.0", // Exclude Apache Software License 2.0 header files
                "META-INF/*.kotlin_module" // Exclude duplicate Kotlin module metadata descriptors
            ) // End of excluded metadata set
        } // End of resources packaging block
        jniLibs { // Configure native shared library packaging and pick-first rules
            pickFirsts += listOf("**/libc++_shared.so") // Pick primary 16 KB aligned libc++_shared.so when bundled across multiple AARs
        } // End of jniLibs packaging block
    } // End of packaging block
} // End of android configuration block

configurations.all { // Apply global dependency resolution exclusions across all configurations
    exclude(group = "xml-apis", module = "xml-apis") // Exclude xml-apis JAR that duplicates Android platform XML classes
    exclude(group = "stax", module = "stax-api") // Exclude stax-api JAR superseded by aalto-xml and Android runtime
} // End of configurations.all block

dependencies { // Declare compile, runtime, and test library dependencies
    implementation(libs.androidx.core.ktx) // AndroidX Core Kotlin extensions including FileProvider

    implementation("androidx.appcompat:appcompat:1.7.0") // AndroidX AppCompat support for system theme compatibility
    implementation("com.google.android.material:material:1.12.0") // Material Components providing Theme.Material3.DayNight.NoActionBar

    implementation("androidx.camera:camera-core:1.4.1") // CameraX core frame capture, ImageProxy, and 16 KB page-aligned JNI utils
    implementation("androidx.camera:camera-camera2:1.4.1") // CameraX Camera2 hardware pipeline implementation
    implementation("androidx.camera:camera-lifecycle:1.4.1") // CameraX lifecycle-aware camera binding support
    implementation("androidx.camera:camera-view:1.4.1") // CameraX PreviewView widget for live viewfinder rendering

    implementation("com.google.mlkit:text-recognition:16.0.1") // Offline Google ML Kit Latin/English OCR recognizer
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1") // Offline Google ML Kit Devanagari (Hindi/Marathi/Sanskrit) OCR recognizer
    implementation("com.google.mlkit:vision-common:17.3.0") // Google ML Kit InputImage and vision frame conversion utilities

    implementation("com.google.mlkit:translate:17.0.3") // Google ML Kit on-device neural machine translation engine
    implementation("com.google.mlkit:language-id:17.0.6") // Google ML Kit offline language identification engine

    implementation("org.apache.poi:poi-ooxml:5.2.3") // Apache POI OOXML engine for spatially accurate Word .docx generation
    implementation("com.fasterxml:aalto-xml:1.3.3") // High-speed non-blocking StAX XML parser required by Apache POI on Android

    implementation("com.itextpdf.android:itext7-core-android:7.2.3") // iText7 PDF engine for multi-page searchable sandwich PDFs

    implementation(libs.androidx.lifecycle.runtime.ktx) // Lifecycle coroutine scope (lifecycleScope) extensions
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7") // ViewModel coroutine scope (viewModelScope) extensions
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7") // Jetpack Compose ViewModel integration utilities
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0") // Kotlin Coroutines Main and background thread dispatchers

    implementation(platform(libs.androidx.compose.bom)) // Jetpack Compose Bill of Materials aligning Compose library versions
    implementation(libs.androidx.activity.compose) // ComponentActivity.setContent Compose host integration
    implementation(libs.androidx.compose.material3) // Material 3 Compose components (Scaffold, Surface, Buttons, Dialogs)
    implementation(libs.androidx.compose.ui) // Core Compose UI layout, modifiers, pointer input, and drawing primitives
    implementation(libs.androidx.compose.ui.graphics) // Compose graphics Canvas, Path, Bitmap, Color, and ColorMatrix APIs
    implementation(libs.androidx.compose.ui.tooling.preview) // Compose IDE @Preview annotation support
    implementation(libs.androidx.compose.foundation) // Compose Foundation layouts, scrolling, LazyColumn, and gestures

    implementation("org.opencv:opencv:4.12.0") // Official OpenCV 4.12.0 native C++ computer vision library with 16 KB ELF alignment

    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1") // Google LiteRT-LM on-device multimodal runtime for <2 GB VLMs (Qwen2-VL, InternVL3.5, FastVLM)
    implementation("com.google.mediapipe:tasks-genai:0.10.35") // Legacy MediaPipe GenAI runtime for multimodal .task bundles (<2 GB)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0") // Microsoft ONNX Runtime Mobile with 16 KB ELF alignment for optional ONNX layout models
    implementation("com.squareup.okhttp3:okhttp:4.12.0") // OkHttp HTTP client for Ollama Mobile local inference endpoint communications

    testImplementation(libs.junit) // JUnit 4 framework for local JVM unit tests
    androidTestImplementation(platform(libs.androidx.compose.bom)) // Compose BOM alignment for instrumented UI tests
    androidTestImplementation(libs.androidx.compose.ui.test.junit4) // Compose UI testing rules for JUnit4
    androidTestImplementation(libs.androidx.espresso.core) // AndroidX Espresso core assertions for instrumented tests
    androidTestImplementation(libs.androidx.junit) // AndroidX JUnit4 runner extensions
    debugImplementation(libs.androidx.compose.ui.test.manifest) // Debug test manifest injection for Compose UI tests
    debugImplementation(libs.androidx.compose.ui.tooling) // Compose layout inspector and live preview tooling for debug builds
} // End of dependencies block
