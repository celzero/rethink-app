package com.celzero.bravedns.tv.ui

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Compose test rule configured for 1080p TV qualifiers with Robolectric [ComponentActivity] registered. */
fun createTvComposeRule(): ComposeContentTestRule {
    val delegate = createComposeRule()
    return object : ComposeContentTestRule by delegate {
        override fun apply(base: Statement, description: Description): Statement {
            val wrapped = delegate.apply(base, description)
            return object : Statement() {
                override fun evaluate() {
                    RuntimeEnvironment.setQualifiers("w960dp-h540dp-land-television-xhdpi")
                    val app = ApplicationProvider.getApplicationContext<Application>()
                    val info = ActivityInfo().apply {
                        packageName = app.packageName
                        name = ComponentActivity::class.java.name
                        exported = true
                    }
                    shadowOf(app.packageManager).addOrUpdateActivity(info)
                    wrapped.evaluate()
                }
            }
        }
    }
}
