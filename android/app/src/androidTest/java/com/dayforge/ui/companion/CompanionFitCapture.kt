package com.dayforge.ui.companion

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** Only isolated fictional content, never the rest of the user's screen. */
@Suppress("DEPRECATION")
internal fun SemanticsNodeInteraction.saveCompanionFit(name: String) {
    val app = InstrumentationRegistry.getInstrumentation().targetContext
    check(app.packageName == "com.dayforge.testbed")
    require(name.matches(Regex("[A-Za-z0-9_-]+")))
    val supplied = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
    val root = if (supplied == null) app.filesDir else File(supplied).canonicalFile.also { output ->
        require(app.externalMediaDirs.filterNotNull().any {
            output == File(it, "additional_test_output").canonicalFile
        })
    }
    val dir = File(root, "companion-fit")
    check(dir.isDirectory || dir.mkdirs())
    val frame = assertIsDisplayed().captureToImage().asAndroidBitmap()
    try {
        File(dir, "$name.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally { frame.recycle() }
}
