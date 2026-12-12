package dev.offlinescan.sample

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OcrTestScreenTest {
    private val compose=createAndroidComposeRule<MainActivity>()
    @get:Rule val rules:org.junit.rules.RuleChain=org.junit.rules.RuleChain.outerRule(
        androidx.test.rule.GrantPermissionRule.grant(android.Manifest.permission.CAMERA)).around(compose)

    @Test fun unreadableRegionImageShowsAnErrorAndKeepsSelectionDisabled() {
        val image = File(compose.activity.cacheDir, "unreadable-region.png")
        image.writeText("invalid image")
        try {
            compose.activity.runOnUiThread {
                compose.activity.setContent { MaterialTheme { OcrTestScreen(image) {} } }
            }
            compose.onNodeWithText("Select text or number region").performScrollTo().performClick()
            compose.waitUntil(10000) {
                compose.onAllNodesWithText("Cannot open this image").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Use selected region").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Select a region").assertDoesNotExist()
        } finally {
            image.delete()
        }
    }

    @Test fun recognizesRenderedPageAndShowsTextAndInspection() {
        val image=File(compose.activity.cacheDir, "ocr-ui-test.png")
        val bitmap=Bitmap.createBitmap(1400,600,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        Canvas(bitmap).drawText("MEMBER 001234",80f,240f,Paint().apply {color=Color.BLACK;textSize=90f;isAntiAlias=true})
        image.outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        bitmap.recycle()
        try {
            compose.activity.runOnUiThread {
                compose.activity.setContent {MaterialTheme {OcrTestScreen(image) {}}}
            }
            compose.onNodeWithText("English").performClick()
            compose.onNodeWithText("Card / scattered text").performClick()
            compose.onNodeWithText("Recognize text").performScrollTo().performClick()
            compose.waitUntil(60000) {
                compose.onAllNodesWithText("MEMBER 001234", substring=true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Highlight recognized words").assertExists()
            compose.onNodeWithText("Inspect image at 100%").performScrollTo().performClick()
            compose.onNodeWithText("100% detail").assertExists()
            // Both dialogs have a Close button. Their semantics roots have no fixed order.
            val viewer = isDialog() and hasAnyDescendant(hasText("100% detail"))
            compose.onNode(hasText("Close") and hasAnyAncestor(viewer)).performClick()
            compose.onNodeWithText("100% detail").assertDoesNotExist()
            compose.onNodeWithText("Select text or number region").performScrollTo().performClick()
            compose.onNodeWithText("Select a region").assertExists()
            compose.waitUntil(10000) { compose.onAllNodesWithTag("ocr-region-image").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Use selected region").assertIsNotEnabled()
            compose.onNodeWithTag("ocr-region-image").performTouchInput {
                swipe(androidx.compose.ui.geometry.Offset(width*0.05f,height*0.1f),
                    androidx.compose.ui.geometry.Offset(width*0.9f,height*0.6f))
            }
            compose.onNodeWithText("Use selected region").assertIsEnabled().performClick()
            compose.onNodeWithText("Highlight recognized words").assertDoesNotExist()
            compose.onNodeWithText("Recognition is limited to your selected rectangle.").assertExists()
            compose.onNodeWithText("Use whole page").performScrollTo().performClick()
            compose.onNodeWithText("Recognition is limited to your selected rectangle.").assertDoesNotExist()
            compose.onNodeWithText("Japanese").performScrollTo().performClick()
            compose.onNodeWithText("Highlight recognized words").assertDoesNotExist()
        } finally {image.delete()}
    }
}
