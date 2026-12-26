package com.dayforge.ui.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionCandidate
import com.dayforge.data.companion.CompanionKind
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.companionDecoder
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.LocalDataSession
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionArtTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun cat(live: () -> Boolean): CompanionCandidate {
        val app = InstrumentationRegistry.getInstrumentation()
        check(app.targetContext.packageName == "com.dayforge.testbed")
        fun id() = UUID.randomUUID().toString()
        val access = CompanionLibraryAccess(LocalDataSession(AuthenticationSession(id(), id()), id(), id()), live)
        val bytes = app.context.assets.open("check-in-companion-v2/cat-clerk-r2.zip").use { it.readBytes() }
        return CompanionCandidate.parse(access, CompanionKind.APPEARANCE, bytes, access::checkLive)
    }
    private fun snapshot(): IntArray {
        val pixels = compose.onNodeWithTag("frame").captureToImage().toPixelMap()
        return IntArray(pixels.width * pixels.height) { at -> pixels[at % pixels.width, at / pixels.width].toArgb() }
    }
    private fun whileDecodeBlocked(action: () -> Unit) {
        runBlocking { withTimeout(10_000) { companionDecoder.lock() } }
        try { action() } finally { companionDecoder.unlock() }
    }
    private val background = Color.Magenta.toArgb()

    @Test fun aNewSaveNeverBorrowsTheLastCelebrationWhileItsImageLoads() {
        val imported = cat { true }
        val pose = mutableStateOf("celebrate")
        compose.setContent {
            Box(Modifier.size(64.dp).background(Color.Magenta).testTag("frame")) {
                CompanionArt(pose.value, imported, 64.dp, dark = false)
            }
        }
        compose.waitUntil(10_000) { snapshot().any { it != background } }
        val celebration = snapshot()
        whileDecodeBlocked {
            compose.runOnIdle { pose.value = "writing" }
            // No neutral frame has been decoded for this owner yet.
            val waiting = snapshot()
            assertFalse("Previous celebration is still on screen", waiting.contentEquals(celebration))
            assertTrue(waiting.all { it == background })
        }
        compose.waitUntil(10_000) { snapshot().any { it != background } }
        assertFalse(snapshot().contentEquals(celebration))
    }

    @Test fun failedSaveUsesOnlyThisOwnersNeutralPixelsUntilConcernedIsReady() {
        val imported = cat { true }
        val pose = mutableStateOf("idle")
        compose.setContent {
            Box(Modifier.size(64.dp).background(Color.Magenta).testTag("frame")) {
                CompanionArt(pose.value, imported, 64.dp, dark = true)
            }
        }
        compose.waitUntil(10_000) { snapshot().any { it != background } }
        val neutral = snapshot()
        compose.runOnIdle { pose.value = "count_mark" }
        compose.waitUntil(10_000) { snapshot().let { pixels ->
            pixels.any { it != background } && !pixels.contentEquals(neutral)
        } }
        val saved = snapshot()
        whileDecodeBlocked {
            compose.runOnIdle { pose.value = "concerned" }
            assertArrayEquals("A failed save may only borrow idle pixels", neutral, snapshot())
        }
        compose.waitUntil(10_000) { !snapshot().contentEquals(neutral) }
        val concerned = snapshot()
        assertTrue(concerned.any { it != background })
        assertFalse(concerned.contentEquals(saved))
        whileDecodeBlocked {
            compose.runOnIdle { pose.value = "count_mark" }
            assertArrayEquals(saved, snapshot())
        }
    }

    @Test fun retainsSameOwnerFrameHitsCachedPoseAndClearsBeforeAnotherAccountCanDraw() {
        var firstLive = true
        val first = cat { firstLive }
        val second = cat { true }
        val appearance = mutableStateOf(first)
        val pose = mutableStateOf("idle")
        whileDecodeBlocked {
            compose.setContent {
                Box(Modifier.size(64.dp).background(Color.Magenta).testTag("frame")) {
                    CompanionArt(pose.value, appearance.value, 64.dp, dark = false)
                }
            }
            assertTrue(snapshot().all { it == background })
        }
        compose.waitUntil(10_000) { snapshot().any { it != background } }
        val idle = snapshot()
        whileDecodeBlocked {
            compose.runOnIdle { pose.value = "writing" }
            assertArrayEquals(idle, snapshot())
        }
        compose.waitUntil(10_000) { !snapshot().contentEquals(idle) }
        val writing = snapshot()
        assertTrue(writing.any { it != background })
        whileDecodeBlocked {
            compose.runOnIdle { pose.value = "idle" }
            // The native decoder cannot run. The original idle pixels must come from this owner's cache.
            compose.waitUntil(5_000) { snapshot().contentEquals(idle) }
            compose.runOnIdle { firstLive = false; appearance.value = second }
            // The same pack ID, revision, pose and dimensions on another account still start empty.
            assertTrue(snapshot().all { it == background })
        }
        compose.waitUntil(10_000) { snapshot().contentEquals(idle) }
    }

    @Test fun fourPandaGesturesMoveOnlyDuringTheExcursionAndReturnToTheOriginalPixels() {
        val pose = mutableStateOf("timer_focus")
        val amount = mutableStateOf(0f)
        compose.setContent {
            Box(Modifier.size(64.dp).background(Color.Magenta).testTag("frame")) {
                CompanionArt(pose.value, null, 64.dp, motion = amount.value)
            }
        }
        for (key in listOf("timer_focus", "timer_pause", "writing", "counting", "waiting", "celebrate")) {
            compose.runOnIdle { pose.value = key }
            val rest = snapshot()
            assertTrue(rest.any { it != background })
            compose.runOnIdle { amount.value = 1f }
            val peak = snapshot()
            if (key == "waiting" || key == "celebrate") assertArrayEquals(key, rest, peak)
            else {
                assertFalse(key, rest.contentEquals(peak))
                assertTrue(key, rest.indices.any { rest[it] != background && rest[it] == peak[it] })
            }
            compose.runOnIdle { amount.value = 0f }
            assertArrayEquals(key, rest, snapshot())
        }
    }

    @Test fun missingImportedPoseUsesTheSameBuiltinPixelsAsTheDefaultAppearance() {
        val imported = cat { true }
        val appearance = mutableStateOf<CompanionCandidate?>(null)
        compose.setContent {
            Box(Modifier.size(48.dp).background(Color.Magenta).testTag("frame")) {
                CompanionArt("missing", appearance.value, 48.dp, dark = false)
            }
        }
        val builtin = snapshot()
        assertTrue(builtin.any { it != background })
        compose.runOnIdle { appearance.value = imported }
        compose.waitUntil(10_000) { snapshot().contentEquals(builtin) }
    }

    @Test fun enforcesOneByteBudgetAcrossOwnersAndReleasesWithoutRecyclingPublishedPixels() {
        val a = Any()
        val b = Any()
        val first = createBitmap(16, 16)
        val second = createBitmap(16, 16)
        val third = createBitmap(16, 16)
        val cache = CompanionPoseCache(first.allocationByteCount * 2)
        cache.store(a, "idle", first)
        cache.store(b, "idle", second)
        assertSame(first, cache.read(a, "idle"))
        cache.store(a, "writing", third)
        assertNull(cache.read(b, "idle"))
        assertSame(third, cache.read(a, "writing"))
        cache.store(b, "idle", second)
        cache.release(a)
        assertNull(cache.read(a, "writing"))
        assertSame(second, cache.read(b, "idle"))
        cache.store(b, "large", createBitmap(64, 64))
        assertNull(cache.read(b, "large"))
        assertFalse(first.isRecycled)
        assertFalse(third.isRecycled)
    }
}
