package com.businesscard.scanner.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * OCR 結果。
 * [plainText] は DB 保存・通常表示用のクリーンなテキスト、
 * [layoutAnnotatedText] は大きな文字に `[LARGE]` ヒントを付与した AI 解析用テキスト。
 */
data class OcrResult(
    val plainText: String = "",
    val layoutAnnotatedText: String = ""
)

class OcrHelper {
    private val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val chinese = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private val japanese = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val korean = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())

    /**
     * EXIF の向き情報を補正して正立状態の Bitmap を読み込む。
     */
    internal fun decodeBitmapWithExif(path: String): Bitmap? {
        val raw = try {
            BitmapFactory.decodeFile(path)
        } catch (_: Exception) {
            null
        } ?: return null

        val orientation = try {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return raw
        }

        return try {
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated != raw) raw.recycle()
            rotated
        } catch (_: Exception) {
            raw
        }
    }

    suspend fun cropCardImage(path: String): Boolean = withContext(Dispatchers.IO) {
        if (path.isBlank()) return@withContext false
        val file = File(path)
        if (!file.exists()) return@withContext false

        val bitmap = decodeBitmapWithExif(file.absolutePath) ?: return@withContext false

        return@withContext try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = suspendCancellableCoroutine<Text?> { cont ->
                japanese.process(inputImage)
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }

            if (visionText != null && visionText.textBlocks.isNotEmpty()) {
                var minLeft = bitmap.width
                var minTop = bitmap.height
                var maxRight = 0
                var maxBottom = 0
                var hasValidBox = false

                for (block in visionText.textBlocks) {
                    val box = block.boundingBox ?: continue
                    hasValidBox = true
                    if (box.left < minLeft) minLeft = box.left
                    if (box.top < minTop) minTop = box.top
                    if (box.right > maxRight) maxRight = box.right
                    if (box.bottom > maxBottom) maxBottom = box.bottom
                }

                if (hasValidBox && maxRight > minLeft && maxBottom > minTop) {
                    val textWidth = maxRight - minLeft
                    val textHeight = maxBottom - minTop

                    val marginX = (textWidth * 0.15f).toInt().coerceAtLeast(20)
                    val marginY = (textHeight * 0.15f).toInt().coerceAtLeast(20)

                    val cropLeft = (minLeft - marginX).coerceIn(0, bitmap.width - 1)
                    val cropTop = (minTop - marginY).coerceIn(0, bitmap.height - 1)
                    val cropRight = (maxRight + marginX).coerceIn(cropLeft + 1, bitmap.width)
                    val cropBottom = (maxBottom + marginY).coerceIn(cropTop + 1, bitmap.height)

                    val cropWidth = cropRight - cropLeft
                    val cropHeight = cropBottom - cropTop

                    if (cropWidth > 100 && cropHeight > 100 &&
                        (cropWidth < bitmap.width * 0.95 || cropHeight < bitmap.height * 0.95)
                    ) {
                        val croppedBitmap = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropWidth, cropHeight)
                        FileOutputStream(file).use { out ->
                            croppedBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        croppedBitmap.recycle()
                        bitmap.recycle()
                        return@withContext true
                    }
                }
            }
            bitmap.recycle()
            false
        } catch (_: Exception) {
            bitmap.recycle()
            false
        }
    }

    suspend fun recognizeFile(context: Context, path: String): String {
        return recognizeFileWithLayout(context, path).plainText
    }

    suspend fun recognizeFileWithLayout(context: Context, path: String): OcrResult = withContext(Dispatchers.IO) {
        if (path.isBlank()) return@withContext OcrResult()
        val file = File(path)
        if (!file.exists()) return@withContext OcrResult()

        val bitmap = decodeBitmapWithExif(file.absolutePath)
        if (bitmap != null) {
            val image = InputImage.fromBitmap(bitmap, 0)
            val res = recognizeWithBitmapLayout(image, bitmap)
            bitmap.recycle()
            return@withContext res
        }
        val image = try {
            InputImage.fromFilePath(context, Uri.fromFile(file))
        } catch (_: Exception) {
            return@withContext OcrResult()
        }
        recognizeLayout(image)
    }

    suspend fun recognizeWithBitmap(image: InputImage, bitmap: Bitmap): String {
        return recognizeWithBitmapLayout(image, bitmap).plainText
    }

    suspend fun recognizeWithBitmapLayout(image: InputImage, bitmap: Bitmap): OcrResult = coroutineScope {
        val latinRes = async { runStructured(latin, image) }
        val chineseRes = async { runStructured(chinese, image) }
        val japaneseRes = async { runStructured(japanese, image) }
        val koreanRes = async { runStructured(korean, image) }
        val pass1 = smartMergeStructured(
            latinRes.await(),
            chineseRes.await(),
            japaneseRes.await(),
            koreanRes.await()
        )

        val lineCount = pass1.plainText.lines().count { it.isNotBlank() }
        val hasEmail = pass1.plainText.contains("@")
        val hasDigits = pass1.plainText.count { it.isDigit() } >= 7
        // 十分な行数と連絡先情報が両方読めている場合のみ 2 パス目をスキップ
        if (lineCount >= 4 && (hasEmail || hasDigits)) {
            return@coroutineScope pass1
        }

        val preprocessed = try {
            preprocessBitmapForGlare(bitmap)
        } catch (_: Exception) {
            null
        }

        if (preprocessed != null) {
            val preprocessedImage = InputImage.fromBitmap(preprocessed, 0)
            val l2 = async { runStructured(latin, preprocessedImage) }
            val c2 = async { runStructured(chinese, preprocessedImage) }
            val j2 = async { runStructured(japanese, preprocessedImage) }
            val k2 = async { runStructured(korean, preprocessedImage) }
            val pass2 = smartMergeStructured(l2.await(), c2.await(), j2.await(), k2.await())
            preprocessed.recycle()

            val mergedPlain = LinkedHashSet<String>()
            pass1.plainText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { mergedPlain.add(it) }
            pass2.plainText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { mergedPlain.add(it) }

            val mergedAnnotated = LinkedHashSet<String>()
            val seenPlain = mutableSetOf<String>()
            fun addAnnotatedLines(text: String) {
                text.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
                    val bare = line.removePrefix(LARGE_PREFIX).trim()
                    if (seenPlain.add(bare)) {
                        mergedAnnotated.add(line)
                    }
                }
            }
            addAnnotatedLines(pass1.layoutAnnotatedText)
            addAnnotatedLines(pass2.layoutAnnotatedText)

            return@coroutineScope OcrResult(
                plainText = mergedPlain.joinToString("\n"),
                layoutAnnotatedText = mergedAnnotated.joinToString("\n")
            )
        }

        pass1
    }

    suspend fun recognize(image: InputImage): String = recognizeLayout(image).plainText

    suspend fun recognizeLayout(image: InputImage): OcrResult = coroutineScope {
        val latinRes = async { runStructured(latin, image) }
        val chineseRes = async { runStructured(chinese, image) }
        val japaneseRes = async { runStructured(japanese, image) }
        val koreanRes = async { runStructured(korean, image) }
        smartMergeStructured(latinRes.await(), chineseRes.await(), japaneseRes.await(), koreanRes.await())
    }

    private fun preprocessBitmapForGlare(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint()

        val cm = ColorMatrix()
        cm.setSaturation(0f)

        val scale = 1.4f
        val translate = (-0.5f * scale + 0.5f) * 255f
        val contrastMatrix = ColorMatrix(floatArrayOf(
            scale, 0f, 0f, 0f, translate,
            0f, scale, 0f, 0f, translate,
            0f, 0f, scale, 0f, translate,
            0f, 0f, 0f, 1f, 0f
        ))
        cm.postConcat(contrastMatrix)

        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        return output
    }

    private fun smartMergeStructured(
        latin: OcrResult,
        chinese: OcrResult,
        japanese: OcrResult,
        korean: OcrResult
    ): OcrResult {
        val japaneseHasKanaOrCjk = japanese.plainText.lines().any { line ->
            line.any { c -> (c.code in 0x3040..0x309F) || (c.code in 0x30A0..0x30FF) } || CjkUtils.containsCjk(line)
        }
        if (japaneseHasKanaOrCjk) {
            return mergePrimaryWithLatinContacts(japanese, latin)
        }

        val chineseHasCjk = chinese.plainText.lines().any { CjkUtils.containsCjk(it) }
        if (chineseHasCjk) {
            return mergePrimaryWithLatinContacts(chinese, latin)
        }

        val koreanHasHangul = korean.plainText.lines().any { line ->
            line.any { c -> (c.code in 0xAC00..0xD7AF) || (c.code in 0x1100..0x11FF) }
        }
        if (koreanHasHangul) {
            return mergePrimaryWithLatinContacts(korean, latin)
        }

        val plainLines = latin.plainText.lines().map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val annotatedLines = latin.layoutAnnotatedText.lines().map { it.trim() }.filter { it.isNotBlank() }.distinct()
        return OcrResult(
            plainText = plainLines.joinToString("\n"),
            layoutAnnotatedText = annotatedLines.joinToString("\n")
        )
    }

    private fun mergePrimaryWithLatinContacts(primary: OcrResult, latin: OcrResult): OcrResult {
        val plainResult = LinkedHashSet<String>()
        primary.plainText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { plainResult.add(it) }

        val annotatedResult = LinkedHashSet<String>()
        primary.layoutAnnotatedText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { annotatedResult.add(it) }

        latin.plainText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
            if (plainResult.none { it.contains(line, ignoreCase = true) || line.contains(it, ignoreCase = true) }) {
                if (line.contains("@") || line.contains("http") || line.contains("www.") || line.any { it.isDigit() }) {
                    plainResult.add(line)
                    annotatedResult.add(line)
                }
            }
        }
        return OcrResult(
            plainText = plainResult.joinToString("\n"),
            layoutAnnotatedText = annotatedResult.joinToString("\n")
        )
    }

    private suspend fun runStructured(recognizer: TextRecognizer, image: InputImage): OcrResult =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { if (cont.isActive) cont.resume(extractStructuredResult(it)) }
                .addOnFailureListener { if (cont.isActive) cont.resume(OcrResult()) }
        }

    private fun extractStructuredResult(visionText: Text): OcrResult {
        val lineBoxes = mutableListOf<LineBox>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val rawText = line.text.trim()
                val text = CjkUtils.normalizeSpacing(rawText)
                if (text.isNotBlank()) {
                    val box = line.boundingBox
                    val top = box?.top ?: 0
                    val left = box?.left ?: 0
                    val height = box?.height() ?: 20
                    lineBoxes.add(LineBox(text, top, left, height))
                }
            }
        }
        if (lineBoxes.isEmpty()) return OcrResult()

        val sortedHeights = lineBoxes.map { it.height }.sorted()
        val medianHeight = sortedHeights[sortedHeights.size / 2].coerceAtLeast(10)
        val largeThreshold = (medianHeight * 1.35f).toInt()
        val avgHeight = lineBoxes.map { it.height }.average().toInt().coerceAtLeast(10)
        val rowThreshold = (avgHeight * 0.6).toInt().coerceAtLeast(12)

        lineBoxes.sortBy { it.top }

        val rows = mutableListOf<MutableList<LineBox>>()
        for (box in lineBoxes) {
            val matchingRow = rows.find { row ->
                row.any { abs(it.top - box.top) <= rowThreshold }
            }
            if (matchingRow != null) {
                matchingRow.add(box)
            } else {
                rows.add(mutableListOf(box))
            }
        }

        rows.sortBy { row -> row.minOf { it.top } }

        val plainLines = mutableListOf<String>()
        val annotatedLines = mutableListOf<String>()
        for (row in rows) {
            row.sortBy { it.left }
            for (box in row) {
                plainLines.add(box.text)
                if (box.height >= largeThreshold) {
                    annotatedLines.add("$LARGE_PREFIX${box.text}")
                } else {
                    annotatedLines.add(box.text)
                }
            }
        }

        return OcrResult(
            plainText = plainLines.joinToString("\n"),
            layoutAnnotatedText = annotatedLines.joinToString("\n")
        )
    }

    private data class LineBox(val text: String, val top: Int, val left: Int, val height: Int)

    fun close() {
        latin.close()
        chinese.close()
        japanese.close()
        korean.close()
    }

    companion object {
        const val LARGE_PREFIX = "[LARGE] "
    }
}
