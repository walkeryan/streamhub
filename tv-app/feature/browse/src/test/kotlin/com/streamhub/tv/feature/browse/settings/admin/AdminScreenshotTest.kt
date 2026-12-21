package com.streamhub.tv.feature.browse.settings.admin

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.SourceTestResult
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import com.streamhub.tv.core.ui.theme.glass
import com.streamhub.tv.feature.browse.BrowseAccess
import com.streamhub.tv.feature.browse.BrowseActions
import com.streamhub.tv.feature.browse.settings.LocalSettingsOverlay
import com.streamhub.tv.feature.browse.settings.SettingsEnv
import com.streamhub.tv.feature.browse.settings.SettingsOverlayHost
import com.streamhub.tv.feature.browse.settings.SettingsOverlayLayer
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Settings → Users and Sources at the TV's size, for review: with -Pstreamhub.screenshots=<dir>
 * writes `settings-admin-<name>.png`. The pane sits where Settings puts it (right of the section
 * list); drawers are drawn by the Settings overlay over it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class AdminScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val env = SettingsEnv(
        BrowseAccess("Alex", permissions = setOf("users.manage", "sources.manage")),
        BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
        notify = { _, _ -> }, open = {},
    )
    private val users = UsersState(loading = false, users = AdminSamples.users, roles = AdminSamples.roles, meId = "u1",
        invites = AdminSamples.invites, audit = AdminSamples.audit)
    private val sources = SourcesState(loading = false, sources = AdminSamples.sources)

    private fun settle(ms: Long = 800) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun shoot(name: String, title: String, scroll: Int = 0, pane: @Composable () -> Unit) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            val host = remember { SettingsOverlayHost() }
            val scrolled = remember { ScrollState(0) }
            // Scrolled once laid out: before that the column has no length to scroll through.
            LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; scrolled.scrollTo(scroll) }
            CompositionLocalProvider(LocalInspectionMode provides true, LocalSettingsOverlay provides host) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    Box(Modifier.size(960.dp, 540.dp).background(glass.backdrop)) {
                        Row(Modifier.fillMaxSize().padding(start = 24.dp, top = 24.dp, end = 28.dp)) {
                            // Where the section list is.
                            Spacer(Modifier.width(236.dp))
                            Column(
                                Modifier.weight(1f).fillMaxHeight().verticalScroll(scrolled).padding(bottom = 48.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Text(title, color = glass.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp, top = 8.dp))
                                pane()
                            }
                        }
                        SettingsOverlayLayer(host, null)
                    }
                }
            }
        }
        settle(1_200)
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        File(out).mkdirs()
        File(out, "settings-admin-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val none = object : UsersActions {}
    private val noSources = object : SourcesActions {}
    private val detail = users.copy(openUserId = "u2", detail = AdminSamples.sam)

    @Test fun people() = shoot("users-people", "Users") { UsersContent(users, none, env) }
    @Test fun pending() = shoot("users-pending", "Users") { UsersContent(users, none, env, UsersDrawer.Pending(AdminSamples.casey)) }
    @Test fun addManaged() = shoot("users-add-managed", "Users") { UsersContent(users, none, env, UsersDrawer.AddManaged) }
    @Test fun userDetail() = shoot("user-detail", "Users") { UsersContent(detail, none, env) }
    @Test fun userDetailAccess() = shoot("user-detail-access", "Users", scroll = 1500) { UsersContent(detail, none, env) }
    @Test fun userDetailDevice() = shoot("user-detail-device", "Users", scroll = 2900) { UsersContent(detail, none, env, UsersDrawer.Device(AdminSamples.sam.sessions.first())) }
    @Test fun userLimit() = shoot("user-detail-limit", "Users", scroll = 1500) { UsersContent(detail, none, env, UsersDrawer.Limit("max_streams")) }
    @Test fun roles() = shoot("roles", "Users") { UsersContent(users.copy(tab = UsersTab.Roles), none, env) }
    @Test fun roleEditor() = shoot("role-editor", "Users") { UsersContent(users.copy(tab = UsersTab.Roles), none, env, UsersDrawer.EditRole(AdminSamples.kids)) }
    @Test fun invites() = shoot("invites", "Users") { UsersContent(users.copy(tab = UsersTab.Invites), none, env) }
    @Test fun inviteLink() = shoot("invite-link", "Users") {
        UsersContent(users.copy(tab = UsersTab.Invites, link = ShownLink("Invite link", "Send this link to the person you are inviting. It is shown only now.", "http://hub.local:8080/invite/9f2c4e7a1b")), none, env)
    }
    @Test fun activity() = shoot("activity", "Users") { UsersContent(users.copy(tab = UsersTab.Activity), none, env) }

    @Test fun sourcesList() = shoot("sources", "Sources") { SourcesContent(sources, noSources, env) }
    @Test fun sourcesServices() = shoot("sources-services", "Sources", scroll = 600) { SourcesContent(sources, noSources, env) }
    @Test fun sourceDrawer() = shoot("source-drawer", "Sources") {
        SourcesContent(sources.copy(tests = mapOf("src1" to SourceTestResult(true, "Connected to Home Plex (3 libraries)."))), noSources, env, SourcesDrawer.Detail("src1"))
    }
    @Test fun addSource() = shoot("add-source", "Sources") { SourcesContent(sources, noSources, env, SourcesDrawer.Add(AddKind.Xtream)) }
    @Test fun plexCode() = shoot("plex-code", "Sources") {
        SourcesContent(sources.copy(plex = PlexLinking("AB12", "https://plex.tv/link")), noSources, env, SourcesDrawer.Plex)
    }
}
