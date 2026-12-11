package com.xiao.feng.features.items.moments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.xiao.feng.agent.data.entity.ModelEntity
import com.xiao.feng.agent.data.entity.ModelProviderEntity
import com.xiao.feng.agent.data.entity.ModelProviderType
import com.xiao.feng.agent.model.LlmImage
import com.xiao.feng.agent.model.LlmMessage
import com.xiao.feng.agent.model.LlmRole
import com.xiao.feng.agent.model.LlmStreamEvent
import com.xiao.feng.agent.model.ModelProviderManager
import com.xiao.feng.features.api.net.models.protobuf.TimelineObjectProto
import com.xiao.feng.features.api.ui.WeMomentsApi
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.WeLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Writes a Moments comment from the post text plus its pictures through DeepSeek's
 * OpenAI-compatible Chat Completions endpoint. `deepseek-flash` accepts images as standard
 * `image_url` content blocks, so the same request also covers text-only posts.
 *
 * Pictures are preferred from the host's local cache; when a post was never opened the image is
 * downloaded straight from the CDN url stored in the post itself, so reading pictures does not
 * depend on WeChat having warmed its cache or on the native media objects being resolvable.
 */
object AutoCommentAi {

    private const val TAG = "AutoCommentAi"
    private const val PROVIDER_ID = "moments_auto_comment"
    private const val MODEL_ROW_ID = "moments_auto_comment_model"
    private const val SESSION_ID = "moments-auto-comment"
    private const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    private const val DEFAULT_MODEL = "deepseek-flash"
    private const val MAX_REPLY_CHARS = 120

    /** Downscale before base64 so a 9-picture post stays well below the request-body limit. */
    private const val MAX_IMAGE_EDGE = 1024
    private const val JPEG_QUALITY = 85

    /** Sns upload element types: 2 = image, 6 = sight/video (see the moments publisher below). */
    private const val MEDIA_TYPE_VIDEO = 6
    private const val HTTP_CONNECT_TIMEOUT_MS = 5_000
    private const val HTTP_READ_TIMEOUT_MS = 10_000
    private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024

    /** Last resort: let the host download the picture the way tapping it would. */
    private const val HOST_FETCH_TIMEOUT_MS = 10_000L

    /**
     * The shared LLM client allows a 10-minute request — fine for an interactive agent turn, but
     * this runs on the serialized Moments worker, so a stalled endpoint must not hold every later
     * automation item hostage.
     */
    private const val REQUEST_TIMEOUT_MS = 60_000L

    data class Config(
        val apiKey: String,
        val baseUrl: String,
        val model: String,
        /** The whole persona prompt: who speaks, personality, tone and reply rules. */
        val persona: String,
        val maxImages: Int,
    )

    /** Returns a ready-to-post comment, or null when the request could not produce one. */
    fun generate(snsInfo: Any?, config: Config): String? {
        val diag = mutableListOf<String>()
        fun finish(message: String, report: List<String>): String? {
            lastReport = report.joinToString("\n")
            WeLogger.i(TAG, message)
            return null
        }
        if (config.apiKey.isBlank()) {
            return finish("DeepSeek API key is not configured", listOf("未配置 API Key"))
        }
        val text = WeMomentsApi.getContentText(snsInfo).orEmpty()
        diag += "文字 ${text.length} 字"
        val images = runBlocking(Dispatchers.IO) { collectImages(snsInfo, config.maxImages, diag) }
        diag += "可用图片 ${images.size} 张"
        if (text.isBlank() && images.isEmpty()) {
            return finish(
                "skipping comment: the post has neither text nor readable images",
                diag,
            )
        }

        val systemMessage = LlmMessage(
            LlmRole.SYSTEM,
            config.persona.trim().ifBlank { DEFAULT_PERSONA },
        )

        fun messagesFor(attached: List<LlmImage>): List<LlmMessage> {
            val userText = buildString {
                append("朋友圈文字：")
                append(text.trim().ifBlank { "（无文字）" })
                if (attached.isNotEmpty()) {
                    append("\n附图 ")
                    append(attached.size)
                    append(" 张，请结合图片内容评论。")
                }
            }
            return listOf(systemMessage, LlmMessage(LlmRole.USER, userText, images = attached))
        }

        val provider = providerFor(config)
        val model = modelFor(config)

        val reply = runCatching { ask(provider, model, messagesFor(images)) }
            .recoverCatching { error ->
                // Some endpoints/models reject image content blocks. Rather than falling back to
                // the fixed template, retry with the post text only so the comment is still written
                // from the post itself.
                if (images.isEmpty()) throw error
                diag += "带图请求失败，改为纯文字重试：${error.message}"
                WeLogger.w(
                    TAG,
                    "request with ${images.size} image(s) failed, retrying with text only",
                    error,
                )
                ask(provider, model, messagesFor(emptyList()))
            }
            .onFailure {
                diag += "请求失败：${it.message}"
                WeLogger.w(TAG, "DeepSeek comment generation failed", it)
            }
            .getOrNull()
            ?.let(::sanitize)
        diag += if (reply != null) "生成成功" else "生成失败"
        lastReport = diag.joinToString("\n")
        return reply
    }

    /** Human-readable summary of the most recent attempt, shown in the feature settings. */
    @Volatile
    var lastReport: String? = null
        private set

    /**
     * Replies to someone who answered our own AI-written comment: the same persona, but the task is
     * a short comeback in the ongoing thread rather than a fresh comment on the post.
     */
    fun generateReply(
        config: Config,
        postText: String,
        ourComment: String,
        replyAuthor: String,
        replyText: String,
    ): String? {
        if (config.apiKey.isBlank()) {
            WeLogger.w(TAG, "skipping comment reply: DeepSeek API key is not configured")
            return null
        }
        val userText = buildString {
            append("朋友圈正文：")
            append(postText.trim().ifBlank { "（无文字）" })
            append("\n你之前在这条朋友圈下写过评论：")
            append(ourComment.trim())
            append("\n「")
            append(replyAuthor.trim().ifBlank { "对方" })
            append("」回复了你的这条评论：")
            append(replyText.trim())
            append("\n请针对这条回复再写一句自然的回应。要求：不超过 30 个字；")
            append("只输出回复本身，不要加引号、不要解释。")
        }
        val messages = listOf(
            LlmMessage(LlmRole.SYSTEM, config.persona.trim().ifBlank { DEFAULT_PERSONA }),
            LlmMessage(LlmRole.USER, userText),
        )
        return runCatching { ask(providerFor(config), modelFor(config), messages) }
            .onFailure { WeLogger.w(TAG, "DeepSeek comment reply generation failed", it) }
            .getOrNull()
            ?.let(::sanitize)
    }

    private fun providerFor(config: Config) = ModelProviderEntity(
        id = PROVIDER_ID,
        type = ModelProviderType.OPENAI_CHAT_COMPLETION,
        name = "DeepSeek",
        baseUrl = config.baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL },
        apiKey = config.apiKey.trim(),
    )

    private fun modelFor(config: Config) = ModelEntity(
        id = MODEL_ROW_ID,
        providerId = PROVIDER_ID,
        modelIdRemote = config.model.trim().ifBlank { DEFAULT_MODEL },
        reasoningEffort = null,
        // Comments are short; skip the thinking pass so replies arrive quickly.
        customJsonOverride = """{"thinking":{"type":"disabled"}}""",
        displayName = "DeepSeek",
        maxTokens = 256,
        supportsVision = true,
    )

    private fun ask(
        provider: ModelProviderEntity,
        model: ModelEntity,
        messages: List<LlmMessage>,
    ): String? {
        val request = ModelProviderManager.buildRequest(
            model = model,
            messages = messages,
            tools = emptyList(),
            sessionId = SESSION_ID,
        )
        return runBlocking(Dispatchers.IO) {
            withTimeout(REQUEST_TIMEOUT_MS) {
                var reply: String? = null
                ModelProviderManager.clientFor(provider).stream(request).collect { event ->
                    when (event) {
                        is LlmStreamEvent.Completed -> reply = event.message.content
                        is LlmStreamEvent.Failed -> throw event.error
                        else -> Unit
                    }
                }
                reply
            }
        }
    }

    /** Collects up to [limit] pictures, from the host cache first and the CDN url otherwise. */
    private suspend fun collectImages(
        snsInfo: Any?,
        limit: Int,
        diag: MutableList<String>,
    ): List<LlmImage> {
        if (limit <= 0) {
            diag += "读取图片数设置为 0，只用文字"
            return emptyList()
        }
        // Read the media list from the stored proto directly: the native object is only needed for
        // local cache paths, and its resolution can fail for background (not-yet-rendered) posts.
        val mediaList = WeMomentsApi.getTimelineProto(snsInfo)?.contentObj?.mediaList.orEmpty()
        if (mediaList.isEmpty()) {
            diag += "帖子内容里没有图片项"
            WeLogger.i(TAG, "post has no media entries")
            return emptyList()
        }
        val nativeMediaList = runCatching {
            WeMomentsApi.getMomentContent(snsInfo)?.nativeMediaList
        }.onFailure {
            WeLogger.w(TAG, "native media list unavailable, relying on CDN urls", it)
        }.getOrNull()
        diag += "图片项 ${mediaList.size} 个，原生对象 ${nativeMediaList?.size ?: -1}"
        WeLogger.i(
            TAG,
            "post media: proto=${mediaList.size}, native=${nativeMediaList?.size ?: -1}",
        )
        val images = mutableListOf<LlmImage>()
        for (index in mediaList.indices) {
            if (images.size >= limit) break
            val media = mediaList[index]
            // 视频不下载本体: 直接用它自带的封面图参与评论, 开销与普通图片一致。
            val isVideo = media.type == MEDIA_TYPE_VIDEO
            val url = if (isVideo) videoCoverUrl(media) else mediaImageUrl(media)
            if (url == null && isVideo) {
                diag += "第 ${index + 1} 项：视频，没有封面图，跳过"
                continue
            }
            diag += "第 ${index + 1} 项：type=${media.type}${if (isVideo) "（视频封面）" else ""} " +
                "url=${url ?: "无"}"

            val cachedPath = if (isVideo) {
                null
            } else {
                runCatching {
                    val nativeMedia = nativeMediaList?.getOrNull(index) ?: return@runCatching null
                    WeMomentsApi.getCachedImagePath(media, nativeMedia)
                }.onFailure {
                    WeLogger.w(TAG, "image $index: cached path lookup failed", it)
                }.getOrNull()
            }

            var bytes = cachedPath?.let(::readCachedBytes)
            var origin = "cache"
            if (bytes == null) {
                bytes = url?.let(::downloadImage)
                origin = if (isVideo) "cover" else "cdn"
            }
            if (bytes == null && !isVideo) {
                val nativeMedia = nativeMediaList?.getOrNull(index)
                if (nativeMedia != null) {
                    origin = "host"
                    // 宿主图片缓存类在部分进程里可能初始化失败 (NoClassDefFoundError),
                    // 图片拿不到就退化成只用文字, 不能让整条朋友圈评论直接失败。
                    bytes = runCatching {
                        WeMomentsApi.ensureImageCached(media, nativeMedia, HOST_FETCH_TIMEOUT_MS)
                            ?.let(::readCachedBytes)
                    }.onFailure {
                        diag += "第 ${index + 1} 张：微信缓存读取异常（${it.javaClass.simpleName}）"
                        WeLogger.w(TAG, "image $index: host image cache failed", it)
                    }.getOrNull()
                }
            }
            if (bytes == null) {
                diag += "第 ${index + 1} 项：缓存、CDN、原生下载都失败"
                WeLogger.w(TAG, "media $index: no cached file, no CDN copy and host download failed")
                continue
            }
            val image = encodeImage(bytes)
            if (image == null) {
                diag += "第 ${index + 1} 项：解码失败（${bytes.size} 字节）"
                WeLogger.w(TAG, "media $index: decode/encode failed (${bytes.size} bytes)")
                continue
            }
            diag += "第 ${index + 1} 项：$origin，${bytes.size} 字节"
            WeLogger.i(TAG, "media $index: using $origin, ${bytes.size} bytes")
            images += image
        }
        WeLogger.i(TAG, "collected ${images.size} image(s) for the comment")
        return images
    }

    /** Cached Moments images may live on WeChat's VFS, so copy them out before reading. */
    private fun readCachedBytes(path: String): ByteArray? {
        val dir = File(HostInfo.application.cacheDir, "auto_comment_ai").apply { mkdirs() }
        val temp = File(dir, "img_${System.nanoTime()}")
        if (!WeMomentsApi.copyExistingFile(path, temp.absolutePath)) return null
        return try {
            temp.takeIf { it.length() > 0L }?.readBytes()
        } finally {
            temp.delete()
        }
    }

    /** The post stores the original picture url; the thumbnail is only a last resort. */
    private fun mediaImageUrl(media: TimelineObjectProto.MediaObjProto): String? =
        listOfNotNull(media.url, media.thumbUrl).firstOrNull { it.startsWith("http") }

    /**
     * 视频项的 [TimelineObjectProto.MediaObjProto.url] 是 mp4 地址, 不能当图片;
     * 只有 [TimelineObjectProto.MediaObjProto.thumbUrl] 才是封面图。
     */
    private fun videoCoverUrl(media: TimelineObjectProto.MediaObjProto): String? =
        media.thumbUrl?.takeIf { it.startsWith("http") }

    private fun downloadImage(rawUrl: String): ByteArray? {
        // Post urls are often plain http; qpic's CDN serves the same object over https, which is
        // what the host process can actually reach on modern Android.
        val candidates = buildList {
            if (rawUrl.startsWith("http://", ignoreCase = true)) {
                add("https://" + rawUrl.substring("http://".length))
            }
            add(rawUrl)
        }
        for (url in candidates) {
            val bytes = runCatching { fetchBytes(url) }
                .onFailure { WeLogger.w(TAG, "image download failed: $url", it) }
                .getOrNull()
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun fetchBytes(url: String): ByteArray? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            connection.readTimeout = HTTP_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            if (connection.responseCode !in 200..299) {
                WeLogger.w(TAG, "image download HTTP ${connection.responseCode}: $url")
                return null
            }
            if (connection.contentLengthLong > MAX_IMAGE_BYTES) {
                WeLogger.w(TAG, "image too large (${connection.contentLengthLong} bytes): $url")
                return null
            }
            connection.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    if (output.size() > MAX_IMAGE_BYTES) {
                        WeLogger.w(TAG, "image exceeded ${MAX_IMAGE_BYTES} bytes, aborting: $url")
                        return null
                    }
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Downscales and re-encodes as JPEG so a 9-picture post stays far below the body limit. */
    private fun encodeImage(source: ByteArray): LlmImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= MAX_IMAGE_EDGE &&
            bounds.outHeight / (sampleSize * 2) >= MAX_IMAGE_EDGE
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(source, 0, source.size, options) ?: return null
        val scaled = scaleDown(decoded, MAX_IMAGE_EDGE)
        return try {
            val jpeg = ByteArrayOutputStream().use { output ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
                output.toByteArray()
            }
            LlmImage(Base64.encodeToString(jpeg, Base64.NO_WRAP), "image/jpeg")
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

    /** Keeps the first non-empty line, drops wrapping quotes and caps the length. */
    private fun sanitize(raw: String): String? {
        val line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val unquoted = line.trim('"', '\'', '“', '”', '‘', '’', '「', '」', '《', '》')
        return unquoted.take(MAX_REPLY_CHARS).takeIf { it.isNotBlank() }
    }

    /** Persona prompt used when the user leaves the setting blank. */
    const val DEFAULT_PERSONA: String =
        "你是我微信里的一位真实好友，正在刷我的朋友圈。你性格随和、爱开玩笑，说话自然口语化。" +
                "根据这条朋友圈的文字和图片，写一句对应的评论。要求：不超过 30 个字；" +
                "只输出评论本身，不要加引号、不要解释、不要用“评论：”之类的标签，" +
                "也不要复述图片里的全部文字。"
}
