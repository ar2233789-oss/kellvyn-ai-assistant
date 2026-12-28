package com.kellvyn.assistant

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KellvynVectorStudioInstrumentedTest {
    @Test
    fun createsEditableSvgAndVerifiedPngPreview() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "vector-studio-test-${System.nanoTime()}")
        val store = KellvynArtifactStore(root)
        val module = KellvynVectorStudio.definition(context, store).factory.create()
        val design = """
            {
              "width": 1920,
              "height": 1080,
              "background": "#101820",
              "shapes": [
                {"type":"rect","x":120,"y":90,"width":1680,"height":900,"radius":48,"fill":"#1B4332","stroke":"#52B788","stroke_width":12},
                {"type":"circle","cx":960,"cy":510,"radius":210,"fill":"#F4A261"},
                {"type":"line","x1":240,"y1":840,"x2":1680,"y2":840,"stroke":"#FFFFFF","stroke_width":12},
                {"type":"text","x":860,"y":760,"text":"KN","font_size":112,"fill":"#FFFFFF"}
              ]
            }
        """.trimIndent()

        try {
            val tool = module.tools.single { it.spec.name == KellvynVectorStudio.RENDER_TOOL }
            val result = tool.execute(
                mapOf("task_id" to "vector-test-1", "design_json" to design)
            )
            assertTrue(result.success)
            assertTrue(result.content.contains("ARTE VETORIAL CRIADA"))
            assertTrue(result.content.contains("integrity=VERIFIED_ON_WRITE"))
            assertTrue(result.content.contains("svg_download=Downloads/Kellvyn/"))
            assertTrue(result.content.contains("png_download=Downloads/Kellvyn/"))
            val svgId = Regex("(?m)^svg_artifact_id=([a-f0-9]{64})$")
                .find(result.content)?.groupValues?.get(1)
            val pngId = Regex("(?m)^png_artifact_id=([a-f0-9]{64})$")
                .find(result.content)?.groupValues?.get(1)
            assertNotNull(svgId)
            assertNotNull(pngId)
            assertTrue(store.verify(requireNotNull(svgId)))
            assertTrue(store.verify(requireNotNull(pngId)))

            val svgName = result.content.lineSequence()
                .first { it.startsWith("svg_download=") }
                .substringAfterLast("/")
            val pngName = result.content.lineSequence()
                .first { it.startsWith("png_download=") }
                .substringAfterLast("/")
            val svgUri = findDownload(context, svgName)
            val pngUri = findDownload(context, pngName)
            val svgText = requireNotNull(context.contentResolver.openInputStream(svgUri))
                .bufferedReader().use { it.readText() }
            assertTrue(svgText.contains("<svg"))
            assertTrue(svgText.contains("<circle"))
            assertTrue(svgText.contains("KN"))
            val pngStream = requireNotNull(context.contentResolver.openInputStream(pngUri))
            val bitmap = pngStream.use { BitmapFactory.decodeStream(it) }
            assertNotNull(bitmap)
            assertEquals(1920, bitmap!!.width)
            assertEquals(1080, bitmap.height)
            bitmap.recycle()
            assertEquals(2, store.listForTask("vector-test-1").size)
        } finally {
            module.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnknownShapesAndOutOfRangeDimensionsWithoutPublishingArtifacts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "vector-studio-invalid-${System.nanoTime()}")
        val store = KellvynArtifactStore(root)
        val module = KellvynVectorStudio.definition(context, store).factory.create()
        try {
            val tool = module.tools.single { it.spec.name == KellvynVectorStudio.RENDER_TOOL }
            val invalidShape = tool.execute(
                mapOf(
                    "task_id" to "vector-invalid-1",
                    "design_json" to """{"width":128,"height":96,"shapes":[{"type":"script","fill":"#FFFFFF"}]}"""
                )
            )
            val invalidDimensions = tool.execute(
                mapOf(
                    "task_id" to "vector-invalid-2",
                    "design_json" to """{"width":2049,"height":2048,"shapes":[{"type":"circle","cx":10,"cy":10,"radius":4,"fill":"#FFFFFF"}]}"""
                )
            )
            assertFalse(invalidShape.success)
            assertFalse(invalidDimensions.success)
            assertTrue(store.listForTask("vector-invalid-1").isEmpty())
            assertTrue(store.listForTask("vector-invalid-2").isEmpty())
        } finally {
            module.close()
            root.deleteRecursively()
        }
    }

    private fun findDownload(context: Context, displayName: String): Uri {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
            arrayOf(displayName),
            null
        )
        cursor.use { rows ->
            val result = requireNotNull(rows) { "Downloads query returned no cursor." }
            assertTrue("Expected $displayName to be published in Downloads/Kellvyn.", result.moveToFirst())
            return ContentUris.withAppendedId(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                result.getLong(result.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            )
        }
    }
}
