package com.dayforge.ui.screens.login

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoginSyncPromptTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun firstSyncShowsReturnToSignInAndBothButtonAndBackDismissWithoutRetry() {
        var returns = 0
        var attempts = 0
        val show = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (show.value) SyncPromptDialog(firstSync = true, errorMessage = "offline",
                    onSync = { attempts++ }, onSkip = { returns++; show.value = false })
            }
        }
        val back = compose.activity.getString(R.string.login_return_to_form)
        compose.onNodeWithText(compose.activity.getString(R.string.login_first_sync_title)).assertIsDisplayed()
        compose.onNodeWithText("offline").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.login_skip)).assertDoesNotExist()
        compose.onNodeWithText(back).performClick()
        compose.onNodeWithText(back).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, returns); show.value = true }
        compose.onNodeWithText(back).assertIsDisplayed()
        pressBack()
        compose.onNodeWithText(back).assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, returns); assertEquals(0, attempts) }
    }

    @Test fun preparedReplicaKeepsTheOptionalSyncAndLaterChoice() {
        var skipped = false
        compose.setContent {
            var visible by remember { mutableStateOf(true) }
            MaterialTheme {
                if (visible) SyncPromptDialog(firstSync = false, errorMessage = null,
                    onSync = { error("Unexpected sync") }, onSkip = { skipped = true; visible = false })
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.login_sync_data_title)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.login_sync_button)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.login_return_to_form)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.login_skip)).performClick()
        compose.runOnIdle { assertTrue(skipped) }
    }
}
