package com.liu.momohelper

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKit
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * 聊天页面 OCR（1.0.31 新能力）：截图 + OCR 读出聊天消息文字。
 *
 * 背景：陌陌聊天消息的文字根本不在无障碍树里（2026-11-13 00:21 对“杨杨得意”聊天
 * 做的 tree_dump seq 5916 只看到标题、在线状态、按钮等 UI 节点，extracted messages
 * 是空的）。liu 自己打字发的消息助手完全看不到。既然助手能打开屏幕、打开聊天页，
 * 就用截图 + OCR 把屏幕上的字认出来。
 *
 * OCR 引擎：1.0.45 起用 Google ML Kit Text Recognition v2（中文 bundled 模型）。
 * 之前用 Tesseract（tess-two 9.1.0）：安卓上又慢（8-12 秒一张）又爱卡住，
 * 90 秒超时都回不来，read_chat 一直修不好。ML Kit 是现在安卓认字的标准做法：
 * 一张图 1.5-2 秒、干净图约 95% 准、稳定不卡死、纯离线、支持中文。
 * 用 bundled 版（模型打进 APK 的 assets，不用首次联网下载；liu 的手机是国行
 * 三星，Play Services 模型下载下不下得来验证不了，bundled 最稳）。
 * 代价是 APK 变大（pipeline .so 约 11MB + 模型约 2.5MB）。
 *
 * 方向判断：陌陌收到的消息气泡在左、发出去的在右。按 OCR 词块的横坐标判断：
 * 左边贴边是 in，右边贴边是 out，居中无法判断的标 unknown。
 */
object ChatOcr {

    data class OcrWord(
        val text: String,
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val conf: Float
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    data class ChatMessage(
        val direction: String, // "in" / "out" / "unknown"
        val text: String,
        val time: String, // 认到的时间戳，没有就 ""
        val confidence: Int
    )

    private const val MIN_CONF = 30f

    /** 1.0.33：OCR 超时（毫秒）。Tesseract 时代 utF8Text 是阻塞式 native 调用，
     *  本身没有超时，两次验证都卡在这一步。ML Kit 是异步 Task，Tasks.await 自带
     *  超时（60 秒），但外层 recognizeWithTimeout 的 60 秒兜底保留：一次
     *  read_chat 无论如何不无限期挂起。 */
    const val OCR_TIMEOUT_MS = 60_000L

    /** 1.0.33：OCR 前把图缩到的最宽像素。1080x2400 全页直接认太慢，缩到 900px
     *  宽像素少约三成，聊天气泡是大字，够用。认完把词坐标按比例放大回原图空间。 */
    private const val MAX_OCR_WIDTH = 900

    /** OCR 在后台线程跑（daemon 线程，不挡进程退出）。 */
    private val OCR_EXECUTOR = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "chat-ocr").apply { isDaemon = true }
    }

    /** ML Kit 识别器单例：首次用时创建，模型常驻内存，后面每次识别 1-2 秒。
     *  创建失败就保持 null，下次再试。 */
    @Volatile
    private var recognizer: TextRecognizer? = null
    private val recognizerLock = Any()

    /** 最近一次创建识别器失败的原因（1.0.47：手机本地日志服务器看不见，
     *  失败原因必须进回执才能定位；recognize() 把它拼进 ocr_init_failed 后面）。 */
    @Volatile
    var lastInitError: String? = null
        private set

    private fun getRecognizer(context: Context): TextRecognizer? {
        recognizer?.let { return it }
        synchronized(recognizerLock) {
            recognizer?.let { return it }
            return try {
                // MlKitInitProvider（Manifest 里声明）已在 App 启动时自动初始化；
                // 这里再调一次是兜底，已初始化时会抛错，直接吞掉继续用。
                try {
                    MlKit.initialize(context.applicationContext)
                } catch (e: Exception) {
                    MomoBridge.log("ChatOcr: MlKit.initialize note: ${e.message}")
                }
                val r = TextRecognition.getClient(
                    ChineseTextRecognizerOptions.Builder().build()
                )
                recognizer = r
                MomoBridge.log("ChatOcr: ML Kit recognizer created")
                r
            } catch (t: Throwable) {
                val msg = "${t.javaClass.simpleName}: ${t.message}".take(300)
                lastInitError = msg
                MomoBridge.log("ChatOcr: create recognizer failed: $msg")
                null
            }
        }
    }

    /** 带超时的 OCR 入口：recognize 在后台线程跑，主调方最多等 OCR_TIMEOUT_MS。
     *  超时返回 ocr_timeout，不让一次 read_chat 无限期挂起。 */
    fun recognizeWithTimeout(bitmap: Bitmap, context: Context): Pair<List<OcrWord>, String?> {
        val future = OCR_EXECUTOR.submit<Pair<List<OcrWord>, String?>> { recognize(bitmap, context) }
        return try {
            future.get(OCR_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            MomoBridge.log("ChatOcr: recognize timeout after ${OCR_TIMEOUT_MS}ms, returning ocr_timeout")
            future.cancel(true)
            emptyList<OcrWord>() to "ocr_timeout"
        } catch (e: Exception) {
            emptyList<OcrWord>() to "ocr_error:${e.message}"
        }
    }

    /** 界面文字黑名单：这些不是聊天内容，OCR 认到了也要扔掉。 */
    private val UI_BLOCKLIST = listOf(
        "聊天助手", "刷新", "去猜拳", "关注她", "找她聊天不迷路",
        "发布了动态", "请输入消息", "今日剩余", "关注",
        "她回复了你", "在线", "她想找你聊聊天", "很高兴遇见你",
        "订阅对方动态", "去猜拳", "发送", "语音", "表情", "更多"
    )

    /** 时间戳正则：11-13 00:18 / 00:18 / 9天前 / 昨天 / 星期一 / 上午 10:23 等。 */
    private val TIME_PATTERNS = listOf(
        Regex("""\d{1,2}-\d{1,2}\s*\d{1,2}:\d{2}"""),
        Regex("""\d{1,2}:\d{2}"""),
        Regex("""\d+天前"""),
        Regex("""昨天|今天|前天|星期[一二三四五六日天]|周[一二三四五六日天]"""),
        Regex("""[上中下]午\s*\d{1,2}:\d{2}""")
    )

    private fun isTimeText(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        return TIME_PATTERNS.any { it.containsMatchIn(t) } &&
            t.replace(Regex("""[\d:.\-天前昨天今周星期上下午\s]"""), "").isEmpty()
    }

    private fun isUiText(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return true
        for (b in UI_BLOCKLIST) {
            if (t == b || t.contains(b)) return true
        }
        // 距离标注（34.09km / 0.68km）和“在线 · 34.09km”不是消息
        if (Regex("""^\d+(\.\d+)?\s*km$""").matches(t)) return true
        if (t.contains("km") && t.length <= 20 && Regex(""".*\d+(\.\d+)?\s*km.*""").matches(t)) return true
        return false
    }

    /** 对一张图跑 ML Kit OCR，返回词块（带坐标和置信度）。出错返回 error 信息。
     *  1.0.45：Tesseract 换成 ML Kit。recognize 是阻塞式调用（Tasks.await，
     *  ML Kit 内部异步转同步），外层 recognizeWithTimeout 另有 60 秒兜底。
     *  ML Kit 的 Element 是词级（中文按词组切），自带 boundingBox 和
     *  confidence（0..1），直接映射成 OcrWord；坐标是小图空间的，按比例放大
     *  回原图（屏幕）空间，parseMessages 看到的仍是屏幕坐标，不用改。 */
    fun recognize(bitmap: Bitmap, context: Context): Pair<List<OcrWord>, String?> {
        val t0 = SystemClock.elapsedRealtime()
        val rec = getRecognizer(context)
            ?: return emptyList<OcrWord>() to "ocr_init_failed${lastInitError?.let { ": $it" } ?: ""}"
        // 1.0.33 下采样：宽超过 900px 就等比缩小，OCR 在小图上跑。
        val scale = if (bitmap.width > MAX_OCR_WIDTH) MAX_OCR_WIDTH.toFloat() / bitmap.width else 1f
        val ocrBitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt(),
                (bitmap.height * scale).toInt(),
                true
            )
        } else {
            bitmap
        }
        val invScale = 1f / scale
        return try {
            val image = InputImage.fromBitmap(ocrBitmap, 0)
            val result = try {
                Tasks.await(rec.process(image), OCR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                return emptyList<OcrWord>() to "ocr_timeout"
            } catch (e: java.util.concurrent.ExecutionException) {
                return emptyList<OcrWord>() to "ocr_error:${e.cause?.message ?: e.message}"
            }
            val words = mutableListOf<OcrWord>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    for (el in line.elements) {
                        val box = el.boundingBox ?: continue
                        val text = el.text
                        if (text.isBlank() || box.width() <= 0 || box.height() <= 0) continue
                        // ML Kit confidence 是 0..1；0 表示没给， fallback 90 分。
                        var conf = el.confidence * 100f
                        if (conf <= 0f) conf = 90f
                        words.add(
                            OcrWord(
                                text.trim(),
                                (box.left * invScale).toInt(),
                                (box.top * invScale).toInt(),
                                (box.right * invScale).toInt(),
                                (box.bottom * invScale).toInt(),
                                conf
                            )
                        )
                    }
                }
            }
            val tOcr = SystemClock.elapsedRealtime() - t0
            MomoBridge.log(
                "ChatOcr: recognize ${bitmap.width}x${bitmap.height} -> " +
                    "${ocrBitmap.width}x${ocrBitmap.height} mlkit " +
                    "ocr_total=${tOcr}ms words=${words.size}"
            )
            if (words.isEmpty()) {
                return emptyList<OcrWord>() to "ocr_no_words"
            }
            words to null
        } catch (t: Throwable) {
            emptyList<OcrWord>() to "ocr_error:${t.message}"
        } finally {
            if (ocrBitmap !== bitmap) {
                try { ocrBitmap.recycle() } catch (e: Exception) { }
            }
        }
    }

    /**
     * 把 OCR 词块解析成聊天消息。
     * 1. 只取消息区（去掉顶部标题栏和底部输入栏）；
     * 2. 扔掉低置信度词和界面文字；
     * 3. 按 y 聚成行，再按行间距和左右位置聚成消息气泡；
     * 4. 时间戳行（单独成行的时间）挂给它下面那条消息；
     * 5. 方向按气泡左右位置判断，居中无法判断的标 unknown。
     */
    fun parseMessages(
        words: List<OcrWord>,
        screenW: Int,
        screenH: Int,
        peer: String
    ): List<ChatMessage> {
        val topBound = (screenH * 0.10).toInt()
        val bottomBound = (screenH * 0.90).toInt()
        val title = "与${peer}对话"
        val kept = words.filter { w ->
            w.conf >= MIN_CONF &&
                w.centerY in topBound..bottomBound &&
                w.text != title &&
                w.text != peer &&
                !isUiText(w.text)
        }
        if (kept.isEmpty()) return emptyList()

        // 按 y 聚成行：中心 y 相差 20px 以内算同一行。
        val sorted = kept.sortedWith(compareBy({ it.centerY }, { it.left }))
        val lines = mutableListOf<MutableList<OcrWord>>()
        for (w in sorted) {
            val line = lines.lastOrNull()
            if (line != null && kotlin.math.abs(w.centerY - line.map { it.centerY }.average()) <= 20) {
                line.add(w)
            } else {
                lines.add(mutableListOf(w))
            }
        }
        // 行内按 x 排序，拼成行文本。
        data class Line(val words: List<OcrWord>, val top: Int, val bottom: Int, val left: Int, val right: Int, val text: String)
        val lineList = lines.map { ws ->
            val ordered = ws.sortedBy { it.left }
            val sb = StringBuilder()
            for ((i, w) in ordered.withIndex()) {
                if (i > 0) {
                    val prev = ordered[i - 1]
                    // 两个都是 ASCII 字母/数字时补个空格，不然 HelloWorld 会粘在一起；中文直接拼。
                    val prevAscii = prev.text.lastOrNull()?.let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } ?: false
                    val curAscii = w.text.firstOrNull()?.let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } ?: false
                    if (prevAscii && curAscii) sb.append(' ')
                }
                sb.append(w.text)
            }
            Line(
                ordered,
                ordered.minOf { it.top }, ordered.maxOf { it.bottom },
                ordered.minOf { it.left }, ordered.maxOf { it.right },
                sb.toString()
            )
        }.sortedBy { it.top }

        // 时间戳行单独拎出来，不当消息；行间距 > 35px 或换边就断成新消息。
        val messages = mutableListOf<ChatMessage>()
        var pendingTime = ""
        var curLines = mutableListOf<Line>()
        fun flush() {
            if (curLines.isEmpty()) return
            val text = curLines.joinToString("") { it.text }
            if (text.isBlank()) { curLines = mutableListOf(); return }
            val left = curLines.minOf { it.left }
            val right = curLines.maxOf { it.right }
            val centerX = (left + right) / 2
            val dir = when {
                left < screenW * 0.15 -> "in"
                right > screenW * 0.85 -> "out"
                left > screenW * 0.30 && right < screenW * 0.70 -> "unknown"
                centerX < screenW / 2 -> "in"
                else -> "out"
            }
            val conf = curLines.flatMap { it.words }.map { it.conf.toInt() }.average().toInt()
            messages.add(ChatMessage(dir, text, pendingTime, conf))
            pendingTime = ""
            curLines = mutableListOf()
        }
        for (line in lineList) {
            val t = line.text.trim()
            // 整行就是时间戳/日期，挂给下一条消息。
            if (isTimeText(t)) {
                pendingTime = t
                continue
            }
            if (curLines.isNotEmpty()) {
                val prev = curLines.last()
                val gap = line.top - prev.bottom
                val prevDir = if (prev.left < screenW * 0.15) "in"
                    else if (prev.right > screenW * 0.85) "out"
                    else if ((prev.left + prev.right) / 2 < screenW / 2) "in" else "out"
                val curDir = if (line.left < screenW * 0.15) "in"
                    else if (line.right > screenW * 0.85) "out"
                    else if ((line.left + line.right) / 2 < screenW / 2) "in" else "out"
                if (gap > 35 || prevDir != curDir) flush()
            }
            curLines.add(line)
        }
        flush()
        return messages
    }
}
