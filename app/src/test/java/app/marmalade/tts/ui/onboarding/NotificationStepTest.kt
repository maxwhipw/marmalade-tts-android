package app.marmalade.tts.ui.onboarding

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.ui.ComposeHost
import app.marmalade.tts.ui.composeInActivity
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Setup's notification step (Android 13+). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationStepTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun ComposeHost.title(): String? =
        semantics().firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.PaneTitle) }

    /** #446: the step read the permission once, so it still asked after the user had granted it there. */
    @Test
    fun `a permission granted in Android's settings shows on coming back`() {
        val context: Context = app
        composeInActivity({
            MarmaladeTtsTheme { NotificationPermissionStep(padding = PaddingValues(), onContinue = {}) }
        }) {
            assertEquals(context.getString(R.string.onboarding_notifications_title), title())
            leaveAndReturn { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) }
            assertEquals(context.getString(R.string.onboarding_notifications_title_granted), title())
        }
    }
}
