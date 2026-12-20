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
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest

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

    /**
     * 朋友圈图片 CDN (mmsns.*.wechat.com / mmsns.qpic.cn) 按 Referer 白名单过滤: 不带 Referer
     * 或 Referer 不匹配时一律回 HTTP 400, 只有宿主自己用的 servicewechat.com 能取到图。
     */
    private const val CDN_REFERER = "https://servicewechat.com/"

    /** Last resort: let the host download the picture the way tapping it would. */
    private const val HOST_FETCH_TIMEOUT_MS = 15_000L

    /** 缩略图小, 宿主下得也快; 这条路走不通时不必等满原图的超时。 */
    private const val HOST_THUMB_FETCH_TIMEOUT_MS = 8_000L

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
            // 诊断同时进日志: 设置页里的报告只活在内存里, 重启就没了, 出问题只能靠日志回溯。
            WeLogger.i(TAG, "$message\n$lastReport")
            return null
        }
        if (config.apiKey.isBlank()) {
            return finish("DeepSeek API key is not configured", listOf("未配置 API Key"))
        }
        val text = WeMomentsApi.getContentText(snsInfo).orEmpty()
        diag += "文字 ${text.length} 字"
        val collected = runBlocking(Dispatchers.IO) { collectImages(snsInfo, config.maxImages, diag) }
        val images = collected.images
        diag += "可用图片 ${images.size} 张"
        // 纯视频朋友圈只有视频本体, 既没有文字也常常拿不到封面; 只要确认是视频就照常评论,
        // 不能让视频帖直接跳过。
        if (text.isBlank() && images.isEmpty() && !collected.hasVideo) {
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
                append(
                    text.trim().ifBlank {
                        if (collected.hasVideo) "（这是一条视频朋友圈，没有文字）" else "（无文字）"
                    }
                )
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
        WeLogger.i(TAG, "AI 评论诊断：\n$lastReport")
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

    /** [collectImages] 的结果: 取到的图片, 以及这条朋友圈是否含视频。 */
    private data class CollectedImages(val images: List<LlmImage>, val hasVideo: Boolean)

    /** Collects up to [limit] pictures, from the host cache first and the CDN url otherwise. */
    private suspend fun collectImages(
        snsInfo: Any?,
        limit: Int,
        diag: MutableList<String>,
    ): CollectedImages {
        // Read the media list from the stored proto directly: the native object is only needed for
        // local cache paths, and its resolution can fail for background (not-yet-rendered) posts.
        val mediaList = WeMomentsApi.getTimelineProto(snsInfo)?.contentObj?.mediaList.orEmpty()
        val hasVideo = mediaList.any { it.type == MEDIA_TYPE_VIDEO }
        if (mediaList.isEmpty()) {
            diag += "帖子内容里没有图片项"
            WeLogger.i(TAG, "post has no media entries")
            return CollectedImages(emptyList(), hasVideo = false)
        }
        if (limit <= 0) {
            diag += "读取图片数设置为 0，只用文字"
            return CollectedImages(emptyList(), hasVideo)
        }
        val nativeMediaList = runCatching {
            WeMomentsApi.getMomentContent(snsInfo)?.nativeMediaList
        }.onFailure {
            WeLogger.w(TAG, "native media list unavailable, relying on CDN urls", it)
        }.getOrNull()
        diag += "图片项 ${mediaList.size} 个，原生对象 ${nativeMediaList?.size ?: -1}"
        WeLogger.i(
            TAG,
            "post media: proto=${mediaList.size}, native=${nativeMediaList?.size ?: -1}, hasVideo=$hasVideo",
        )
        val images = mutableListOf<LlmImage>()
        for (index in mediaList.indices) {
            if (images.size >= limit) break
            val media = mediaList[index]
            // 视频不下载本体: 直接用它自带的封面图参与评论, 开销与普通图片一致。
            val isVideo = media.type == MEDIA_TYPE_VIDEO
            val urls = if (isVideo) {
                listOfNotNull(videoCoverUrl(media))
            } else {
                // 原图地址失败时再试缩略图, 两者都是可直接下载的 CDN 图片。
                listOfNotNull(media.url, media.thumbUrl)
                    .filter { it.startsWith("http") }
                    .distinct()
            }
            if (isVideo && urls.isEmpty()) {
                // 视频项本身不带封面 url 时, 先看宿主是否已把首帧缩略图落在本地 (列表里渲染过就有);
                // 拿不到也只是少一张图, 视频帖仍然照常评论。
                val thumbBytes = nativeMediaList?.getOrNull(index)
                    ?.let { runCatching { WeMomentsApi.getVideoThumbCachePath(it) }.getOrNull() }
                    ?.let(::readCachedBytes)
                if (thumbBytes != null) {
                    val cover = encodeImage(thumbBytes)
                    if (cover != null) {
                        diag += "第 ${index + 1} 项：视频，用本地封面 ${thumbBytes.size} 字节"
                        images += cover
                        continue
                    }
                }
                diag += "第 ${index + 1} 项：视频，没有封面图，按纯视频评论"
                continue
            }
            diag += "第 ${index + 1} 项：type=${media.type}${if (isVideo) "（视频封面）" else ""} " +
                "url=${urls.firstOrNull() ?: "无"}"

            val nativeMedia = if (isVideo) null else nativeMediaList?.getOrNull(index)
            // 图片优先用缩略图: 列表里刷到过的帖子宿主早就把缩略图落盘了, 读它远快于等原图,
            // 体积也小, 模型照样看得懂。缩略图彻底拿不到时才退回原图流程, 只为避免评论丢图。
            var bytes = nativeMedia?.let { cachedImageBytes(media, it, thumb = true) }
            var origin = "缩略图缓存"
            if (bytes == null && nativeMedia != null) {
                origin = "宿主缩略图"
                val fetched = runCatching {
                    WeMomentsApi.downloadImageByHost(
                        media,
                        nativeMedia,
                        HOST_THUMB_FETCH_TIMEOUT_MS,
                        downType = 1,
                    )
                }.onFailure {
                    diag += "第 ${index + 1} 张：缩略图下载异常（${it.javaClass.simpleName}）"
                    WeLogger.w(TAG, "image $index: host thumbnail download failed", it)
                }.getOrNull()
                bytes = fetched?.path?.let(::readCachedBytes)?.takeUnless(::isPlaceholderImage)
                if (bytes == null) {
                    diag += "第 ${index + 1} 张：缩略图未取到（${fetched?.status ?: "宿主下载异常"}），改试原图"
                }
            } else if (bytes == null && !isVideo) {
                diag += "第 ${index + 1} 张：没有原生媒体对象，无法让微信取缩略图"
            }
            if (bytes == null && !isVideo) {
                // 缩略图这条路没走通: 退回原图 (本地原图缓存 → 让宿主下载原图)。
                // CDN 直连只会拿到微信的「暂时无法查看」占位图, 真图必须让宿主自己下。
                bytes = nativeMedia?.let { cachedImageBytes(media, it, thumb = false) }
                origin = "原图缓存"
                if (bytes == null && nativeMedia != null) {
                    origin = "宿主原图"
                    val fetched = runCatching {
                        WeMomentsApi.downloadImageByHost(media, nativeMedia, HOST_FETCH_TIMEOUT_MS)
                    }.onFailure {
                        diag += "第 ${index + 1} 张：宿主下载异常（${it.javaClass.simpleName}）"
                        WeLogger.w(TAG, "image $index: host download failed", it)
                    }.getOrNull()
                    bytes = fetched?.path?.let(::readCachedBytes)?.takeUnless(::isPlaceholderImage)
                    if (bytes == null) {
                        diag += "第 ${index + 1} 张：${fetched?.status ?: "宿主下载异常"}"
                    }
                }
            }
            if (bytes == null && isVideo) {
                // 朋友圈图片的 CDN 直连只会回「暂时无法查看」占位图, 只有视频封面还值得试一下。
                bytes = downloadFirstAvailable(urls, index, diag)?.takeUnless(::isPlaceholderImage)
                origin = "cover"
                if (bytes != null) {
                    diag += "第 ${index + 1} 项：封面 CDN 可用"
                }
            }
            if (bytes == null) {
                diag += "第 ${index + 1} 项：缓存、宿主下载、CDN 都拿不到可用图片"
                WeLogger.w(TAG, "media $index: no cached file, no host download and no usable CDN copy")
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
        return CollectedImages(images, hasVideo)
    }

    /** Cached Moments images may live on WeChat's VFS, so copy them out before reading. */
    /**
     * 微信 CDN 对没有授权的请求回的是 120x120 的「暂时无法查看」占位图 (5093 字节 PNG)。
     * 把它发给模型只会得到「图挂了兄弟」这类评论, 所以按指纹一律丢掉。
     */
    private const val PLACEHOLDER_IMAGE_BYTES = 5_093
    private const val PLACEHOLDER_IMAGE_MD5 = "fee9458c29cdccf10af7ec01155dc7f0"

    private fun isPlaceholderImage(bytes: ByteArray): Boolean {
        if (bytes.size != PLACEHOLDER_IMAGE_BYTES) return false
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) } == PLACEHOLDER_IMAGE_MD5
    }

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

    /**
     * 视频项的 [TimelineObjectProto.MediaObjProto.url] 是 mp4 地址, 不能当图片;
     * 只有 [TimelineObjectProto.MediaObjProto.thumbUrl] 才是封面图。
     */
    private fun videoCoverUrl(media: TimelineObjectProto.MediaObjProto): String? =
        media.thumbUrl?.takeIf { it.startsWith("http") }

    /** 读该媒体宿主已落盘的本地图片; [thumb] 为 true 时只读缩略图, 否则只读原图。 */
    private fun cachedImageBytes(
        media: TimelineObjectProto.MediaObjProto,
        nativeMedia: Any,
        thumb: Boolean,
    ): ByteArray? {
        val path = runCatching {
            if (thumb) {
                WeMomentsApi.getCachedThumbImagePath(media, nativeMedia)
            } else {
                WeMomentsApi.getCachedImagePath(media, nativeMedia)
            }
        }.onFailure {
            WeLogger.w(TAG, "cached ${if (thumb) "thumbnail" else "image"} path lookup failed", it)
        }.getOrNull()
        return path?.let(::readCachedBytes)?.takeUnless(::isPlaceholderImage)
    }

    /** 依次尝试每个候选地址 (原图 → 缩略图), 并把失败原因写进诊断报告。 */
    private fun downloadFirstAvailable(
        urls: List<String>,
        index: Int,
        diag: MutableList<String>,
    ): ByteArray? {
        for (rawUrl in urls) {
            for (url in schemeCandidates(rawUrl)) {
                val bytes = runCatching { fetchBytes(url) }
                    .onFailure {
                        diag += "第 ${index + 1} 项：下载失败（${it.message ?: it.javaClass.simpleName}）"
                        WeLogger.w(TAG, "media $index: download failed: $url", it)
                    }
                    .getOrNull()
                if (bytes != null && bytes.isNotEmpty()) return bytes
            }
            // 宿主的 cleartext 策略可能直接拒绝明文 http, 原始 socket 不受该策略约束。
            // 部分朋友圈地址在库里没带查询参数, CDN 会回 400, 再补一组微信常用的参数试一次。
            if (rawUrl.startsWith("http://", ignoreCase = true)) {
                val withParams = rawUrl +
                    (if ('?' in rawUrl) "&" else "?") +
                    "wx_fmt=jpeg&tp=wxpic&wxfrom=5&wx_lazy=1&wx_co=1"
                for (candidate in listOf(rawUrl, withParams)) {
                    val bytes = runCatching { fetchBytesRawHttp(candidate) }
                        .onFailure {
                            diag += "第 ${index + 1} 项：socket 下载失败（${it.message ?: it.javaClass.simpleName}）"
                            WeLogger.w(TAG, "media $index: raw socket download failed: $candidate", it)
                        }
                        .getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) return bytes
                }
            }
        }
        return null
    }

    /** Post urls are often plain http; qpic's CDN serves the same object over https. */
    private fun schemeCandidates(rawUrl: String): List<String> = buildList {
        if (rawUrl.startsWith("http://", ignoreCase = true)) {
            add("https://" + rawUrl.substring("http://".length))
        }
        add(rawUrl)
    }

    private fun fetchBytes(url: String): ByteArray? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            connection.readTimeout = HTTP_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            connection.setRequestProperty("Accept", "image/*,*/*;q=0.8")
            connection.setRequestProperty("Referer", CDN_REFERER)
            if (connection.responseCode !in 200..299) {
                throw IOException("HTTP ${connection.responseCode}")
            }
            if (connection.contentLengthLong > MAX_IMAGE_BYTES) {
                throw IOException("body too large (${connection.contentLengthLong} bytes)")
            }
            connection.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    if (output.size() > MAX_IMAGE_BYTES) {
                        throw IOException("body exceeded $MAX_IMAGE_BYTES bytes")
                    }
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 直接用原始 socket 发 HTTP/1.1 请求。部分宿主把明文 http 禁在系统网络栈里,
     * 但朋友圈 CDN 的图片地址常常只有 http, 这条路径能绕开该限制。
     */
    private fun fetchBytesRawHttp(rawUrl: String, depth: Int = 0): ByteArray? {
        if (depth > 2) throw IOException("too many redirects")
        val url = URL(rawUrl)
        if (!url.protocol.equals("http", ignoreCase = true)) return null
        val host = url.host
        val port = if (url.port > 0) url.port else 80
        val path = url.file.ifEmpty { "/" }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), HTTP_CONNECT_TIMEOUT_MS)
            socket.soTimeout = HTTP_READ_TIMEOUT_MS
            val request = "GET $path HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "User-Agent: Mozilla/5.0 (Linux; Android 14)\r\n" +
                "Accept: image/*,*/*;q=0.8\r\n" +
                "Referer: $CDN_REFERER\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(request.toByteArray())
                flush()
            }
            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readAsciiLine(input) ?: throw IOException("empty response")
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("bad status line")
            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            if (code in 300..399) {
                val location = headers["location"] ?: throw IOException("HTTP $code without location")
                return fetchBytesRawHttp(URL(url, location).toString(), depth + 1)
            }
            if (code !in 200..299) throw IOException("HTTP $code")
            val length = headers["content-length"]?.toLongOrNull()
            if (length != null && length > MAX_IMAGE_BYTES) {
                throw IOException("body too large ($length bytes)")
            }
            val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
            return (if (chunked) readChunkedBody(input) else input.readBytes())
                .takeIf { it.isNotEmpty() && it.size <= MAX_IMAGE_BYTES }
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (line.isEmpty()) null else line.toString()
            if (value == '\n'.code) return line.toString().trimEnd('\r')
            if (value != '\r'.code) {
                line.append(value.toChar())
                if (line.length > 8192) throw IOException("header line too long")
            }
        }
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val size = readAsciiLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: break
            if (size == 0) break
            val buffer = ByteArray(size)
            var read = 0
            while (read < size) {
                val count = input.read(buffer, read, size - read)
                if (count < 0) break
                read += count
            }
            output.write(buffer, 0, read)
            readAsciiLine(input)
            if (output.size() > MAX_IMAGE_BYTES) throw IOException("body exceeded $MAX_IMAGE_BYTES bytes")
        }
        return output.toByteArray()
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
