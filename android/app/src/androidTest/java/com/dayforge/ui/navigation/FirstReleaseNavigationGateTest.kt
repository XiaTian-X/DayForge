package com.dayforge.ui.navigation

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.api.GrantFixture
import com.dayforge.data.local.LocalSyncAccess
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

    private fun restore(afterRestart: LocalSyncAccess?, expected: String, expectedGraphMounts: Int) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val invocation = UUID.randomUUID().toString()
        val source = AtomicReference<LocalSyncAccess?>(GrantFixture.access)
        val restoredBundles = AtomicInteger()
        val mounts = AtomicInteger()
        val detailMounts = AtomicInteger()
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity !is ComponentActivity || activity.intent.getStringExtra("gate-test") != invocation) return
                if (state != null) restoredBundles.incrementAndGet()
                activity.setContent {
                    FirstReleaseNavigationGate(load = { source.get() }, login = { Text("Login") }) {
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
                source.set(afterRestart)
                scenario.recreate()
                compose.onNodeWithText(expected).assertIsDisplayed()
                assertEquals(1, restoredBundles.get())
                assertEquals(expectedGraphMounts, mounts.get())
                assertEquals(if (expected == "Private detail") 2 else 1, detailMounts.get())
                if (expected != "Private detail") compose.onNodeWithText("Private detail").assertDoesNotExist()
            }
        } finally { app.unregisterActivityLifecycleCallbacks(callback) }
    }
}
