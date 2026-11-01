/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.fragment

import android.app.Application
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.fragment.app.FragmentActivity
import com.celzero.bravedns.R
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.settings.ConfigureMenuContent
import com.celzero.bravedns.ui.compose.settings.ConfigureMenuState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ConfigureFragmentDesignContractTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun groupedMenuHidesAdvancedAndDispatchesSettingsClick() {
        val host = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = host.get()
        activity.setTheme(R.style.AppThemeWhite)
        host.setup()
        try {
            val state = ConfigureMenuState(activity)
            var clicked = false
            state.fsOthersCard.setOnClickListener { clicked = true }
            activity.setContent { RethinkTheme { ConfigureMenuContent(state) } }
            for (id in listOf(R.string.fs_configure_category_protection,
                R.string.fs_configure_category_apps_activity, R.string.fs_configure_category_system)) {
                compose.onNodeWithText(activity.getString(id)).assertExists()
            }
            compose.onAllNodes(hasClickAction()).assertCountEquals(9)
            compose.runOnIdle { state.fsAdvancedCard.visibility = View.GONE }
            compose.onAllNodes(hasClickAction()).assertCountEquals(8)
            compose.onNodeWithText(state.fsOthersTv.text.toString()).performScrollTo().performClick()
            compose.runOnIdle { assertTrue(clicked) }
        } finally {
            host.pause().stop().destroy()
        }
    }
}
