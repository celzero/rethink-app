/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.compose.utilities

import com.celzero.bravedns.ui.compose.controls.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.viewinterop.AndroidView
import com.celzero.bravedns.ui.activity.WelcomeActivity
import com.celzero.bravedns.ui.activity.WelcomeActivity.Companion.SLIDE_COUNT
import com.celzero.bravedns.ui.custom.WelcomeIllustrationView
import com.celzero.bravedns.util.Utilities
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.celzero.bravedns.R
import com.celzero.bravedns.ui.compose.themeColor
import kotlinx.coroutines.flow.distinctUntilChanged

/** ViewPager's currentItem changes synchronously, before its scroll animation settles. */
class WelcomePermission(val title: Int, val description: Int, val granted: Boolean,
    val optional: Boolean = false, val request: () -> Unit)

class WelcomeUiState(initial: Int = 0) {
    var currentItem by mutableIntStateOf(initial.coerceIn(0, SLIDE_COUNT - 1))
    var requestVersion by mutableIntStateOf(0)
    var pending by mutableStateOf(false)
    var ready by mutableStateOf(false)
    var permissions by mutableStateOf(emptyList<WelcomePermission>())
    fun goTo(page: Int) {
        currentItem = page
        pending = true
        requestVersion++
    }
}

@Composable
fun WelcomeScreen(state: WelcomeUiState, skip: () -> Unit, start: () -> Unit) {
    val navigation = WelcomeActivity.resolveNavigationState(state.currentItem, SLIDE_COUNT, state.ready)
    val context = LocalContext.current
    val pager = rememberPagerState(initialPage = state.currentItem) { SLIDE_COUNT }
    LaunchedEffect(state.requestVersion) {
        if (!state.pending) return@LaunchedEffect
        val request = state.requestVersion
        try { pager.animateScrollToPage(state.currentItem) }
        finally { if (request == state.requestVersion) { state.currentItem = pager.currentPage; state.pending = false } }
    }
    LaunchedEffect(pager) {
        snapshotFlow { pager.currentPage }.distinctUntilChanged().collect { if (!state.pending) state.currentItem = it }
    }
    val titles = listOf(R.string.slide_2_title, R.string.dns_title, R.string.firewall_title,
        R.string.tour_step_proxy_title, R.string.hsf_start_dialog_header)
    val descriptions = listOf(R.string.slide_2_desc, R.string.dns_desc, R.string.firewall_desc,
        R.string.tour_step_rpn_desc, R.string.hsf_start_dialog_message)
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(themeColor(R.attr.colorSurfaceVariant), themeColor(com.google.android.material.R.attr.colorSurface)))).safeDrawingPadding()) {
        HorizontalPager(pager, Modifier.weight(1f).testTag("welcome.pager")) { page ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AndroidView(factory = { WelcomeIllustrationView(it) },
                    modifier = Modifier.fillMaxWidth().height(if (page == SLIDE_COUNT - 1) 110.dp else 200.dp),
                    update = {
                        it.mode = WelcomeIllustrationView.Mode.entries[page]
                        it.isReadyState = state.ready
                    })
                val title = if (page == SLIDE_COUNT - 1) {
                    val name = if (Utilities.isAlphaBuild()) R.string.app_name_alpha else R.string.app_name
                    stringResource(titles[page], stringResource(name))
                } else stringResource(titles[page])
                Text(title, Modifier.padding(top = 12.dp).semantics { heading() },
                    style = utilityTextStyle(resolveUtilityStyle(context, com.google.android.material.R.attr.textAppearanceHeadlineMedium), weight = android.graphics.Typeface.BOLD),
                    color = themeColor(R.attr.colorOnSurface), textAlign = TextAlign.Center)
                Text(stringResource(descriptions[page]), Modifier.padding(top = 20.dp, bottom = 24.dp),
                    style = utilityTextStyle(resolveUtilityStyle(context, com.google.android.material.R.attr.textAppearanceBodyLarge)),
                    color = themeColor(R.attr.primaryTextColor), textAlign = TextAlign.Center)
                when (page) {
                    0 -> Text(listOf(R.string.lbl_on_device, R.string.lbl_private, R.string.lbl_secure)
                        .map { stringResource(it) }.joinToString(" · "))
                    1 -> Text(listOf(R.string.other_dns_list_tab1, R.string.lbl_dot, R.string.lbl_dc_abbr, R.string.lbl_odoh)
                        .map { stringResource(it) }.joinToString(" · "))
                    2 -> Text(listOf(R.string.lbl_app_wise, R.string.isolate, R.string.lbl_logs)
                        .map { stringResource(it) }.joinToString(" · "))
                    3 -> {
                        val comingSoon = WelcomeActivity.shouldShowComingSoonForRpn(Utilities.isFdroidFlavour(), Utilities.isAlphaBuild())
                        Text(stringResource(if (comingSoon) R.string.coming_soon_toast else R.string.rpn_title))
                        Text(stringResource(R.string.rpn_desc_four))
                        Text(stringResource(R.string.fs_configure_proxy_desc))
                    }
                    4 -> {
                        Text(stringResource(R.string.lbl_action_required))
                        state.permissions.forEach { permission ->
                            if (WelcomeActivity.shouldShowOptionalSection(permission.optional)) Text(stringResource(R.string.lbl_optional))
                            Card(onClick = permission.request, enabled = !permission.granted,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(stringResource(permission.title))
                                        Text(stringResource(permission.description), style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text(stringResource(if (permission.granted) R.string.lbl_allowed else R.string.allow))
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = themeColor(R.attr.divider))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (navigation.skipVisibility == android.view.View.VISIBLE) OriginalButton("activity_welcome:btn_skip", skip, Modifier.testTag("welcome.skip")) { Text(stringResource(R.string.skip), color = themeColor(R.attr.primaryLightColorText)) }
            else Spacer(Modifier.width(64.dp))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) {
                repeat(SLIDE_COUNT) { index -> Box(Modifier.padding(horizontal = 4.dp).size(8.dp).background(themeColor(R.attr.svgStrokeColor).copy(alpha = if (state.currentItem == index) 1f else 80f/255), CircleShape)
                    .semantics { selected = state.currentItem == index; contentDescription = "${index + 1} / $SLIDE_COUNT" }) }
            }
            OriginalButton("activity_welcome:btn_next", { if (state.currentItem == SLIDE_COUNT - 1) start() else state.goTo(state.currentItem + 1) }, Modifier.testTag("welcome.next")) { Text(stringResource(navigation.nextTextRes)) }
        }
    }
}

@Composable fun AppLockScreen() {
    Surface(Modifier.fillMaxSize(), color = themeColor(R.attr.background)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            utilityImage(R.drawable.ic_launcher, Modifier.size(108.dp), stringResource(R.string.app_name))
        }
    }
}

/** Alerts' baseline controller and adapter are disabled; retain the empty visible surface. */
@Composable fun AlertsScreen() { Surface(Modifier.fillMaxSize(), color = themeColor(R.attr.background)) {} }
