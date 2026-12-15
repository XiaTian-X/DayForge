package com.dayforge.ui.navigation

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.api.GrantFixture
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.ui.screens.recovery.LocalReplicaRecoveryEntry
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FirstReleaseNavigationGateTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun savedPrivateDetailCannotMountBeforeBootstrap() = restore(null, "Login", 1)
    @Test fun sameCommittedOfflineReplicaRestoresItsDetail() = restore(GrantFixture.access, "Private detail", 2)
    @Test fun anotherLoginCannotRestoreTheFormerAccountsDetail() {
        val old = GrantFixture.access
        val fresh = old.copy(session = old.session.copy(authentication = old.session.authentication.copy(generation = UUID.randomUUID().toString())))
        restore(fresh, "Open detail", 2)
    }

    @Test fun twoFailedLocalReadsKeepSavedDetailUnmountedUntilRetrySucceedsInSameActivity() {
        val reads = AtomicInteger()
        val finishCheck = CompletableDeferred<Unit>()
        withRestoredGate(afterRestart = {
            if (reads.incrementAndGet() <= 2) throw IOException("local read")
            finishCheck.await()
            GrantFixture.access
        }) { assertMounts ->
            fun assertFailed(expectedReads: Int) {
                compose.onNodeWithText(label(R.string.navigation_local_check_failed)).assertIsDisplayed()
                compose.onNodeWithText("Private detail").assertDoesNotExist()
                compose.onNodeWithText("Login").assertDoesNotExist()
                assertEquals(expectedReads, reads.get())
                assertMounts(1, 1)
            }
            assertFailed(1)
            compose.onNodeWithText(label(R.string.replica_display_retry)).performClick()
            assertFailed(2)
            compose.onNodeWithText(label(R.string.replica_display_retry)).performClick()
            compose.onNodeWithContentDescription(label(R.string.session_preparation_checking)).assertIsDisplayed()
            compose.onNodeWithText("Private detail").assertDoesNotExist()
            assertEquals(3, reads.get())
            assertMounts(1, 1)
            finishCheck.complete(Unit)
            compose.onNodeWithText("Private detail").assertIsDisplayed()
            assertMounts(2, 2)
        }
    }

    @Test fun failedLocalReadKeepsOriginalLoginAndAvailableRecoveryReachableWithoutAnotherCheck() {
        val reads = AtomicInteger()
        val recoveries = AtomicInteger()
        withRestoredGate(afterRestart = { reads.incrementAndGet(); throw IOException("local read") },
            openRecovery = { recoveries.incrementAndGet() }) { assertMounts ->
            compose.onNodeWithText(label(R.string.replica_recovery_title)).performScrollTo().performClick()
            assertEquals(1, recoveries.get())
            compose.onNodeWithText(label(R.string.login_title)).performScrollTo().performClick()
            compose.onNodeWithText("Login").assertIsDisplayed()
            compose.onNodeWithText("Private detail").assertDoesNotExist()
            assertEquals(1, reads.get())
            assertMounts(1, 1)
        }
    }

    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun restore(afterRestart: LocalSyncAccess?, expected: String, expectedGraphMounts: Int) =
        withRestoredGate(afterRestart = { afterRestart }) { assertMounts ->
            compose.onNodeWithText(expected).assertIsDisplayed()
            assertMounts(expectedGraphMounts, if (expected == "Private detail") 2 else 1)
            if (expected != "Private detail") compose.onNodeWithText("Private detail").assertDoesNotExist()
        }

    private fun withRestoredGate(
        afterRestart: suspend () -> LocalSyncAccess?,
        openRecovery: (() -> Unit)? = null,
        verify: ((Int, Int) -> Unit) -> Unit
    ) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val invocation = UUID.randomUUID().toString()
        val reopened = AtomicBoolean(false)
        val restoredBundles = AtomicInteger()
        val mounts = AtomicInteger()
        val detailMounts = AtomicInteger()
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity !is ComponentActivity || activity.intent.getStringExtra("gate-test") != invocation) return
                if (state != null) restoredBundles.incrementAndGet()
                activity.setContent {
                    CompositionLocalProvider(LocalReplicaRecoveryEntry provides openRecovery) {
                        FirstReleaseNavigationGate(
                            load = { if (reopened.get()) afterRestart() else GrantFixture.access },
                            login = { Text("Login") }
                        ) {
                            val nav = rememberNavController()
                            DisposableEffect(Unit) { mounts.incrementAndGet(); onDispose {} }
                            NavHost(nav, startDestination = "home") {
                                composable("home") { Button(onClick = { nav.navigate("detail") }) { Text("Open detail") } }
                                composable("detail") {
                                    DisposableEffect(Unit) { detailMounts.incrementAndGet(); onDispose {} }
                                    Text("Private detail")
                                }
                            }
                        }
                    }
                }
            }
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(callback)
        try {
            val intent = Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("gate-test", invocation)
            ActivityScenario.launch<ComponentActivity>(intent).use { scenario ->
                compose.onNodeWithText("Open detail").performClick()
                compose.onNodeWithText("Private detail").assertIsDisplayed()
                reopened.set(true)
                scenario.recreate()
                verify { graph, detail ->
                    assertEquals(graph, mounts.get())
                    assertEquals(detail, detailMounts.get())
                }
                assertEquals(1, restoredBundles.get())
            }
        } finally { app.unregisterActivityLifecycleCallbacks(callback) }
    }
}
