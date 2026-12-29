package com.macedonga.visor.core.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** What a fulfilment request says about the camera. */
internal class Visual(
    // UnderstandingResult.visualContext (2.4): the image itself, when it is small enough to ship inline.
    val inline: ByteArray?,
    val imageUuid: String,
    val captureHandle: String,
    // The glasses decided this question needs the camera (visualContext.requiresImageCapture,
    // UnderstandingResult.imageCaptureConfirmation, OnDeviceIntent.multimodalInvocationConfirmed).
    val glassesWantImage: Boolean,
) {
    val glassesCaptured: Boolean get() = inline != null || imageUuid.isNotEmpty() || captureHandle.isNotEmpty()

    companion object {
        val NONE = Visual(null, "", "", false)

        fun from(request: Map<Int, Any?>): Visual {
            val understanding = request[2].asStruct()
            val context = understanding[4].asStruct()
            val onDevice = request[55].asStruct()
            val inline = context[4].asBytes().takeIf { it.size > 100 } ?: context[16].asBytes().takeIf { it.size > 100 }
            return Visual(
                inline = inline,
                imageUuid = context[3].asText(),
                captureHandle = context[8].asText(),
                glassesWantImage = context[20] == true || understanding[5] == true || onDevice[8] == true,
            )
        }
    }
}

/** A question that is about what the wearer is looking at. */
internal fun soundsVisual(transcript: String): Boolean = VISUAL.containsMatchIn(transcript.lowercase())

private val KO_CAP = Regex("""찍어|찍고|촬영\s*(?:해|해서|하고)|사진\s*(?:찍|촬영|한\s*장|으로\s*(?:번역|해석|읽|설명|알려|분석|검색|확인|봐|보여))""")
private val KO_ANA = Regex("""번역|해석|읽어|읽기|설명|알려|뭐야|뭔지|무엇|무슨|보조|도와|분석|검색|봐\s*줘|봐줘|요약|정리|이름|가격|얼마|확인""")
private val KO_PAST = Regex("""방금|아까|갤러리|앨범|저장된|어디|찍지\s*(?:마|말)|사진\s*(?:말고|없이|빼고|안\s*찍|넣지\s*마|해상도|화질|용량|크기|설정|기능|모드|비율|저장\s*(?:했|됐|되|돼|법|방법))|(?:저장|메모)\s*(?:했니|했어|했냐|한\s*거야|됐니|됐어|할\s*수\s*있|하지\s*마|하지\s*말|하는\s*법)""")
private val KO_DIR = Regex("""앞에\s*(?:뭐|머(?:\s|$|[?!.,~]|야|지|니|냐|죠|에|예|임|든|라|고)|있|보)|눈\s*앞에|(?:보고\s*있는|쳐다\s*보는|바라\s*보는)\s*(?:게|거|것|건|이|저)|(?:내가|지금)\s*보는\s*(?:게|거|것|건|이|저).{0,6}(?:뭐|머(?:야|지|니|냐|죠|에|예|임|든|라|고)|뭔|먼(?:지|데|가요|야|임|들)|무슨|어떤|누구|얼마|설명|알려|표현|묘사|봐)|들고\s*있는(?!\s*(?:생각|기분|느낌|걱정|고민|계획|꿈|마음))|보이는\s*(?:게|거|것|건)(?!\s*같)|(?:이게|이거|이건|저게|저거|저건)\s*(?:뭐|머(?:야|지|니|냐|죠|에|예|임|든|라|고)|뭔|먼(?:지|데|가요|야|임|들)|누구|얼마|무슨(?!\s*(?:뜻|말|소리|의미)))|여기\s*(?:뭐|머)라고\s*(?:써|쓰여|적혀)|저\s*(?:사람|분|건물|가게|차|나무|꽃).{0,8}(?:누구|뭐|머(?:야|지|니|냐|죠|에|예|임|든|라|고)|뭔|먼(?:지|데|가요|야|임|들)|무슨|어떤|얼마)|저기\s*(?:걸어가는|서\s*있는|앉아\s*있는|지나가는|있는|가는|오는).{0,10}(?:누구|뭐|머(?:야|지|니|냐|죠|에|예|임|든|라|고)|뭔|먼(?:지|데|가요|야|임|들)|무슨|어떤)|이\s*(?:글자|표지판|메뉴|간판|라벨|영수증)|이거\s*번역|이거\s*읽어|이거\s*봐|읽어\s*줘|번역해\s*줘""")
private val EN_CAP_ANA = Regex("""\b(?:take|snap|capture)\s+(?:a\s+)?(?:photo|picture|pic)\s+(?:and|to)\s+(?:translate|read|describe|explain|identify|check|analyze|analyse|help|tell|see|look)\b""", RegexOption.IGNORE_CASE)

internal fun isVisualAnalysisRequest(transcript: String): Boolean {
    val t = transcript.trim()
    if (t.isEmpty() || KO_PAST.containsMatchIn(t)) return false
    if (KO_DIR.containsMatchIn(t)) return true
    if (KO_CAP.containsMatchIn(t) && KO_ANA.containsMatchIn(t)) return true
    return EN_CAP_ANA.containsMatchIn(t)
}

private val VISUAL_WORDS = listOf(
    "look", "looking", "see", "seeing", "read this", "read that", "read the", "describe", "what is this", "what's this",
    "what is that", "what's that", "in front of me", "identify", "what am i", "which is this", "how much is this",
    "translate this", "picture", "pictures", "photo", "photos",
    "guarda", "vedi", "vedo", "leggi", "leggimi", "descrivi", "descrivimi", "cos'è questo", "cos'è quello", "che cos'è", "cosa c'è",
    "davanti a me", "foto", "cosa sto",
    "nhìn thấy", "đang nhìn", "trước mặt", "cái gì đây", "đây là gì", "cái này là gì", "đọc giúp", "đọc cái", "mô tả",
    "dịch cái này", "tấm ảnh", "bức ảnh",
)

// Whole words only, so "seems" or "outlook" do not count; "inquadr" takes any ending.
private val VISUAL = Regex("(?<!\\p{L})(" + VISUAL_WORDS.joinToString("|") { Regex.escape(it) } + "|inquadr\\p{L}*)(?!\\p{L})")

/**
 * Whatever the glasses sent, as a JPEG a model takes: the file may be a bare JPEG or HEIC, or
 * packed behind the assistant's event data, so it is searched for an image and re-encoded.
 */
internal fun toModelJpeg(bytes: ByteArray, maxSide: Int = 640, quality: Int = 65): ByteArray? {
    val (decoded, at) = decodeAt(bytes, 0, maxSide)?.let { it to 0 }
        ?: indexOf(bytes, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))?.let { i -> decodeAt(bytes, i, maxSide)?.let { it to i } }
        ?: indexOf(bytes, "ftyp".toByteArray())?.takeIf { it >= 4 }?.let { i -> decodeAt(bytes, i - 4, maxSide)?.let { it to i - 4 } }
        ?: return null
    val bitmap = upright(decoded, bytes, at)
    if (bitmap !== decoded) decoded.recycle()
    val scale = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
    val sized = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
    if (sized !== bitmap) bitmap.recycle()
    val out = ByteArrayOutputStream()
    return try {
        sized.compress(Bitmap.CompressFormat.JPEG, quality, out)
        out.toByteArray()
    } finally {
        sized.recycle()
    }
}

// The glasses' photos are landscape with Exif orientation 6. The decode ignores it and the JPEG made here drops it,
// so without this the model sees a portrait photo on its side (#50).
private fun upright(bitmap: Bitmap, bytes: ByteArray, offset: Int): Bitmap {
    val orientation = runCatching {
        ExifInterface(ByteArrayInputStream(bytes, offset, bytes.size - offset))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val degrees = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
}

// Decoded at the largest power-of-two reduction that keeps the long side at least [maxSide].
private fun decodeAt(bytes: ByteArray, offset: Int, maxSide: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, offset, bytes.size - offset, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    BitmapFactory.decodeByteArray(bytes, offset, bytes.size - offset, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

private fun indexOf(haystack: ByteArray, needle: ByteArray): Int? {
    outer@ for (i in 0..haystack.size - needle.size) {
        for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
        return i
    }
    return null
}
