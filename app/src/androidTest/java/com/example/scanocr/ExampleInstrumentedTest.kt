package com.example.scanocr // Declare Android instrumented test package

import androidx.test.ext.junit.runners.AndroidJUnit4 // Import AndroidJUnit4 test runner for device execution
import androidx.test.platform.app.InstrumentationRegistry // Import InstrumentationRegistry to access target app Context
import org.junit.Assert.assertEquals // Import assertEquals assertion helper
import org.junit.Test // Import JUnit4 @Test annotation
import org.junit.runner.RunWith // Import @RunWith annotation to bind AndroidJUnit4 runner

/**
 * Instrumented test executing on an Android emulator or physical device to verify application package wiring.
 */
@RunWith(AndroidJUnit4::class) // Execute test class with AndroidX JUnit4 instrumentation runner
class ExampleInstrumentedTest { // Define device-level instrumented verification suite
    @Test // Mark package-name verification method as an instrumented JUnit test
    fun useAppContext() { // Verify target application Context resolves expected package identifier
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext // Obtain Android Context of app under test
        assertEquals("com.example.scanocr", appContext.packageName) // Assert installed package name matches com.example.scanocr
    } // Close useAppContext test
} // Close ExampleInstrumentedTest class
