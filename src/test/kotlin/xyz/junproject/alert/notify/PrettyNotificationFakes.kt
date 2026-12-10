package xyz.junproject.alert.notify

import com.sun.net.httpserver.HttpServer
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.Assertions.*
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Properties
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 꾸민 알림(메일 HTML · 디스코드 임베드 · 슬랙 블록)의 테스트가 함께 쓰는 가짜와 읽는 도구.
 * 채널은 지금의 공개 생성자와 `send(notification)` 으로만 부르고, 받는 쪽이 받은 것을 본다 — 구현의 새 타입에 기대지 않는다.
 */
object PrettyMarkers {
    /** 웹훅 주소의 비밀 조각 — 본문 · 오류 문구 · 로그 어디에도 나오면 안 된다 */
    const val DISCORD_PATH = "/api/webhooks/4242/MARKER-pretty-discord-Rq7z"
    const val SLACK_PATH = "/services/T042/B042/MARKER-pretty-slack-Vb3n"
    /** 받는 쪽이 거절할 때 돌려주는 본문 — 이것도 어디에도 실리면 안 된다 */
    const val REJECTION_BODY = "{\"message\":\"Invalid Form Body MARKER-reject-body-Jk2p\",\"code\":50035}"
    const val LEAK_FRAGMENT = "MARKER"

    const val MAIL_FROM = "alert-from@example.invalid"
    const val MAIL_TO = "ops-to@example.invalid"

    /** 잘렸다는 표시로 받아들이는 글 — 이 가운데 하나가 잘린 본문에 있어야 한다 */
    val TRUNCATION_SIGNS = listOf("…", "잘림", "잘렸")
}

/**
 * 가짜 웹훅 받는 쪽 — 요청마다 [statuses] 를 차례로 쓰고, 다 쓰면 마지막 값을 계속 쓴다. [STALL] 이면 답하지 않고 붙잡는다.
 * 4xx 에는 [PrettyMarkers.REJECTION_BODY] 를 실어 답한다(디스코드가 형식 오류에 내는 꼴).
 */
class ScriptedWebhook(path: String, vararg statuses: Int) : AutoCloseable {
    companion object { const val STALL = -1 }

    val bodies = CopyOnWriteArrayList<String>()
    private val script = ConcurrentLinkedQueue(statuses.toList())
    @Volatile private var last = statuses.lastOrNull() ?: 200
    private val release = CountDownLatch(1)

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            bodies += exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val status = script.poll() ?: last
            try {
                when {
                    status == STALL -> { release.await(); exchange.sendResponseHeaders(200, -1) }
                    status in 400..499 -> {
                        val body = PrettyMarkers.REJECTION_BODY.toByteArray()
                        exchange.sendResponseHeaders(status, body.size.toLong())
                        exchange.responseBody.write(body)
                    }
                    else -> exchange.sendResponseHeaders(status, -1)
                }
            } catch (_: Exception) {
                // 보낸 쪽이 시간 제한으로 끊었다
            } finally {
                exchange.close()
            }
        }
        executor = Executors.newCachedThreadPool { task -> Thread(task, "fake-pretty-webhook").apply { isDaemon = true } }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}$path"

    fun payloads(mapper: ObjectMapper): List<JsonNode> = bodies.map { mapper.readTree(it) }

    override fun close() { release.countDown(); server.stop(0) }
}

/** 연결을 받자마자 아무 답 없이 끊는 받는 쪽 — 연결 수를 센다(응답이 없는 실패에 다시 보내지 않는지 볼 때) */
class HangUpReceiver(path: String) : AutoCloseable {
    val connections = AtomicInteger(0)
    private val socket = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    private val acceptor = Thread {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            connections.incrementAndGet()
            runCatching { client.getInputStream().read(ByteArray(1024)); client.close() }
        }
    }.apply { isDaemon = true; start() }

    val url: String = "http://127.0.0.1:${socket.localPort}$path"

    override fun close() { socket.close(); acceptor.join(1000) }
}

/**
 * 가짜 메일 발신 — 실제 메일 서버에 닿지 않는다. MIME 메일은 한 번 바이트로 써서 다시 읽은 꼴로 남긴다
 * (받는 메일 앱이 보는 것과 같게 — 인코딩 · 글자 집합이 실제로 적용된 뒤의 모습). 글자 메일(SimpleMailMessage)도 따로 남긴다.
 */
class MimeRecordingMailSender : JavaMailSender {
    private val session: Session = Session.getInstance(Properties())
    val mimeMessages = CopyOnWriteArrayList<MimeMessage>()
    val rawMimeMessages = CopyOnWriteArrayList<ByteArray>()
    val simpleMessages = CopyOnWriteArrayList<SimpleMailMessage>()

    override fun createMimeMessage(): MimeMessage = MimeMessage(session)
    override fun createMimeMessage(contentStream: InputStream): MimeMessage = MimeMessage(session, contentStream)

    override fun send(vararg mimeMessages: MimeMessage) {
        for (message in mimeMessages) {
            val bytes = ByteArrayOutputStream().also { message.writeTo(it) }.toByteArray()
            rawMimeMessages += bytes
            this.mimeMessages += MimeMessage(session, ByteArrayInputStream(bytes))
        }
    }

    override fun send(vararg simpleMessages: SimpleMailMessage) { this.simpleMessages += simpleMessages }

    val sentCount: Int get() = mimeMessages.size + simpleMessages.size
}

/** 받은 MIME 메일 하나를 읽는 도구 */
class ReadMail(val message: MimeMessage) {
    data class Leaf(val contentType: ContentType, val text: String, val parentType: ContentType?)

    val leaves: List<Leaf> = mutableListOf<Leaf>().also { collect(message, null, it) }

    private fun collect(part: Part, parent: ContentType?, into: MutableList<Leaf>) {
        val type = ContentType(part.contentType)
        val content = part.content
        if (content is Multipart) {
            for (index in 0 until content.count) collect(content.getBodyPart(index), type, into)
        } else {
            into += Leaf(type, if (content is String) content else "", parent)
        }
    }

    private fun leaf(primary: String, sub: String) = leaves.filter { it.contentType.match("$primary/$sub") }

    val textParts get() = leaf("text", "plain")
    val htmlParts get() = leaf("text", "html")

    /** 글자 본문(줄 끝은 \n 으로 맞춘다 — 전송 중 CRLF 가 된다) */
    val text: String get() = textParts.single().text.replace("\r\n", "\n")
    val html: String get() = htmlParts.single().text
}

/** HTML 을 문자열로 읽는 도구 — 파서 의존성 없이(새 의존성 금지) 정규식으로 본다 */
object HtmlLook {
    private val tag = Regex("<[!/?]?[a-zA-Z][^>]*>")
    private val styleBlock = Regex("(?is)<style\\b[^>]*>(.*?)</style\\s*>")
    private val headBlock = Regex("(?is)<head\\b[^>]*>.*?</head\\s*>")
    private val comment = Regex("(?s)<!--.*?-->")
    /** 가장 안쪽 칸만 — 안에 다른 칸 · 표가 없는 td · th (메일 HTML 은 표 안에 표를 넣어 배치한다) */
    private val cell = Regex("(?is)<t([dh])\\b[^>]*>((?:(?!<t[dh]\\b|<table\\b).)*?)</t\\1\\s*>")
    private val paragraph = Regex("(?is)<p\\b[^>]*>(.*?)</p\\s*>")
    private val entity = Regex("&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);")
    private val bareAmpersand = Regex("&(?!(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);)")
    private val color = Regex("#[0-9a-fA-F]{6}\\b|#[0-9a-fA-F]{3}\\b|rgba?\\([^)]*\\)")

    /** 모든 태그(속성 포함)의 글 */
    fun tags(html: String): List<String> = tag.findAll(html).map { it.value }.toList()

    /** 태그 + `<style>` 안의 글 — 바깥 주소 · 색 값을 찾을 자리(사람이 읽는 글은 뺀다) */
    fun markup(html: String): List<String> = tags(html) + styleBlock.findAll(html).map { it.groupValues[1] }.toList()

    fun unescape(text: String): String = entity.replace(text) { match ->
        val name = match.groupValues[1]
        when {
            name.startsWith("#x") || name.startsWith("#X") -> String(Character.toChars(name.substring(2).toInt(16)))
            name.startsWith("#") -> String(Character.toChars(name.substring(1).toInt()))
            else -> when (name) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
                else -> match.value
            }
        }
    }

    private fun stripTags(fragment: String) = tag.replace(comment.replace(fragment, " "), " ")

    /** 사람이 보는 글 — `<head>` · `<style>` · 주석을 빼고 태그를 지우고 엔티티를 푼 뒤 빈칸을 하나로 */
    fun visibleText(html: String): String =
        collapse(unescape(stripTags(styleBlock.replace(headBlock.replace(html, " "), " "))))

    fun collapse(text: String) = text.replace(Regex("\\s+"), " ").trim()

    /** 표의 가장 안쪽 칸(td · th)의 글 — 순서대로 */
    fun cells(html: String): List<String> = cell.findAll(html).map { collapse(unescape(stripTags(it.groupValues[2]))) }.toList()

    /** 문단(p)의 글 */
    fun paragraphs(html: String): List<String> = paragraph.findAll(html).map { collapse(unescape(stripTags(it.groupValues[1]))) }.toList()

    fun bareAmpersands(html: String): List<String> = bareAmpersand.findAll(html).map { html.substring(maxOf(0, it.range.first - 10), minOf(html.length, it.range.last + 10)) }.toList()

    /** 태그 · 스타일 안의 색 값(소문자) */
    fun colors(html: String): Set<String> = markup(html).flatMap { part -> color.findAll(part).map { it.value.lowercase().replace(" ", "") } }.toSet()

    /** 바깥 것을 부르는 자리 — 주소로 시작하는 src · href, url(, <link, <script, @import */
    fun externalReferences(html: String): List<String> {
        val found = mutableListOf<String>()
        val external = Regex("(?i)\\b(src|href|background|action|poster|srcset)\\s*=\\s*[\"']?\\s*(https?:|//)")
        for (part in markup(html)) {
            if (external.containsMatchIn(part)) found += part
            if (part.contains("url(", ignoreCase = true)) found += part
            if (part.contains("@import", ignoreCase = true)) found += part
        }
        if (Regex("(?i)<link\\b").containsMatchIn(html)) found += "<link"
        if (Regex("(?i)<script\\b").containsMatchIn(html)) found += "<script"
        return found
    }

    private val innermostRow = Regex("(?is)<tr\\b[^>]*>((?:(?!<tr\\b).)*?)</tr\\s*>")
    private val leaf = Regex("(?is)<(td|th|span|div|b|strong|em|i|p|a|font|li|h[1-6])\\b[^>]*>([^<]*)</\\1\\s*>")
    private val conditionalComment = Regex("(?is)<!--\\[if[^\\]]*\\]>(.*?)<!\\[endif\\]-->")

    /** 가장 안쪽 행(tr)의 보이는 글 — 안에 다른 행이 없는 tr */
    fun innermostRows(html: String): List<String> = innermostRow.findAll(html).map { collapse(unescape(stripTags(it.groupValues[1]))) }.toList()

    /** 이름과 값이 같은 행 안에 이 차례로 있는가(배치가 두 칸이든 한 칸이든) */
    fun sameRow(html: String, name: String, value: String): Boolean = innermostRows(html).any { row ->
        val at = row.indexOf(name)
        at >= 0 && row.indexOf(value, at + name.length) >= 0
    }

    /** 잎 요소(안에 다른 태그가 없는 요소)의 글과 그 자리(원래 HTML 의 위치) — 칩 · 배지 · 카드 낱말을 찾을 때 */
    data class Leaf(val at: Int, val text: String, val openTag: String)
    fun leaves(html: String): List<Leaf> = leaf.findAll(html).map { match ->
        Leaf(match.range.first, collapse(unescape(match.groupValues[2])), match.value.substring(0, match.value.indexOf('>') + 1))
    }.toList()

    /** Outlook 용 조건부 주석(`<!--[if mso]> … <![endif]-->`)의 안쪽 */
    fun conditionalComments(html: String): List<String> = conditionalComment.findAll(html).map { it.groupValues[1] }.toList()

    /** 글이 굵게(또는 강조 요소로) 그려졌는가 — 그 글을 바로 담은 요소가 b · strong · font-weight 600 이상 */
    fun isBold(html: String, text: String): Boolean {
        val escaped = Regex.escape(text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
        return Regex("(?is)<(b|strong)\\b[^>]*>[^<]*?$escaped").containsMatchIn(html) ||
            Regex("(?is)<[a-z][a-z0-9]*\\b[^>]*font-weight\\s*:\\s*(bold|bolder|[6-9]00)[^>]*>[^<]*?$escaped").containsMatchIn(html)
    }

    /** "이름: 값" 이 이어진 두 칸으로 있는가(이름 칸 끝의 `:` 는 있어도 된다) */
    fun hasRow(cells: List<String>, name: String, value: String): Boolean =
        cells.zipWithNext().any { (left, right) -> left.removeSuffix(":").trim() == name && right == value }
}

/** 디스코드 웹훅 본문을 읽는 도구 */
object DiscordLook {
    fun items(node: JsonNode): List<JsonNode> = if (node.isArray) (0 until node.size()).map { node.get(it) } else emptyList()

    fun embeds(payload: JsonNode) = items(payload.path("embeds"))

    private fun string(node: JsonNode): String? = if (node.isMissingNode || node.isNull) null else node.asString()

    /** 한도를 세는 칸들(공식 문서의 합계 6000자에 드는 칸) */
    fun countedStrings(embed: JsonNode): List<String> = listOfNotNull(
        string(embed.path("title")), string(embed.path("description")),
        string(embed.path("footer").path("text")), string(embed.path("author").path("name")),
    ) + items(embed.path("fields")).flatMap { listOfNotNull(string(it.path("name")), string(it.path("value"))) }

    /** 사람이 보는 글 전부(대체 글 content 포함) — 마크다운 무력화의 역슬래시 · 0폭 글자를 걷어 낸다 */
    fun visibleText(payload: JsonNode): String {
        val all = listOfNotNull(string(payload.path("content"))) + embeds(payload).flatMap { countedStrings(it) }
        return HtmlLook.collapse(all.joinToString("\n").replace("\u200B", "").replace(Regex("\\\\(?=[^A-Za-z0-9가-힣\\s])"), ""))
    }

    /**
     * 임베드의 글만(content 는 빼고) — 본문 · 이름은 여기서 읽는다. 마크다운 무력화의 역슬래시 · 0폭 글자를 걷어 내되
     * 빈칸 · 줄바꿈은 그대로 둔다(글 사이는 줄바꿈 하나).
     */
    fun embedText(payload: JsonNode): String =
        embeds(payload).flatMap { countedStrings(it) }.joinToString("\n").replace("\u200B", "").replace(Regex("\\\\(?=[^A-Za-z0-9가-힣\\s])"), "")

    /** 웹훅 본문(JSON 글)에서 바로 — 다른 패키지의 기존 테스트가 쓴다 */
    fun embedText(mapper: ObjectMapper, body: String): String = embedText(mapper.readTree(body))

    /** 사람이 보는 칸의 글(무력화 검사 대상 — 걷어 내지 않은 그대로) */
    fun rawTexts(payload: JsonNode): List<String> =
        listOfNotNull(string(payload.path("content"))) + embeds(payload).flatMap { countedStrings(it) }

    /** 공식 문서의 한도(https://docs.discord.com/developers/resources/message#embed-object-embed-limits · Execute Webhook) */
    fun assertWithinLimits(payload: JsonNode, label: String) {
        val embeds = embeds(payload)
        assertTrue(embeds.size in 1..10, "$label: embeds 가 1~10개가 아니다: ${embeds.size} — $payload")
        val content = string(payload.path("content"))
        if (content != null) assertTrue(content.length <= 2000, "$label: content 가 2000자를 넘는다: ${content.length}")
        var total = 0
        for (embed in embeds) {
            string(embed.path("title"))?.let { assertTrue(it.isNotEmpty() && it.length <= 256, "$label: title 길이 ${it.length}") }
            string(embed.path("description"))?.let { assertTrue(it.isNotEmpty() && it.length <= 4096, "$label: description 길이 ${it.length}") }
            string(embed.path("footer").path("text"))?.let { assertTrue(it.isNotEmpty() && it.length <= 2048, "$label: footer.text 길이 ${it.length}") }
            string(embed.path("author").path("name"))?.let { assertTrue(it.isNotEmpty() && it.length <= 256, "$label: author.name 길이 ${it.length}") }
            val fields = items(embed.path("fields"))
            assertTrue(fields.size <= 25, "$label: fields 가 25개를 넘는다: ${fields.size}")
            for (field in fields) {
                val name = string(field.path("name")) ?: ""
                val value = string(field.path("value")) ?: ""
                assertTrue(name.isNotBlank() && name.length <= 256, "$label: field.name 이 비었거나 256자를 넘는다: '${name.take(40)}' (${name.length})")
                assertTrue(value.isNotBlank() && value.length <= 1024, "$label: field.value 가 비었거나 1024자를 넘는다: '${value.take(40)}' (${value.length})")
            }
            val color = embed.path("color")
            if (!color.isMissingNode && !color.isNull) {
                assertTrue(color.isIntegralNumber && color.asLong() in 0..0xFFFFFF, "$label: color 가 0~0xFFFFFF 정수가 아니다: $color")
            }
            assertTrue(string(embed.path("title")) != null || string(embed.path("description")) != null || fields.isNotEmpty(),
                "$label: 빈 임베드다: $embed")
            total += countedStrings(embed).sumOf { it.length }
        }
        assertTrue(total <= 6000, "$label: 임베드 글의 합계가 6000자를 넘는다: $total")
    }

    /** 멘션을 모두 끈다 — allowed_mentions.parse 가 빈 배열이고 users · roles 가 없거나 비었다 */
    fun assertMentionsOff(payload: JsonNode, label: String) {
        val allowed = payload.path("allowed_mentions")
        assertTrue(allowed.isObject, "$label: allowed_mentions 가 없다: $payload")
        assertTrue(allowed.path("parse").isArray && allowed.path("parse").size() == 0, "$label: allowed_mentions.parse 가 빈 배열이 아니다: $allowed")
        for (key in listOf("users", "roles")) {
            val list = allowed.path(key)
            assertTrue(list.isMissingNode || (list.isArray && list.size() == 0), "$label: allowed_mentions.$key 가 비어 있지 않다: $allowed")
        }
    }

    /** 무력화되지 않은 마스크 링크 `[글](주소` — 역슬래시로 막지 않은 `[` … `](` */
    private val maskedLink = Regex("(?<!\\\\)\\[[^\\[\\]\\n]*(?<!\\\\)\\]\\(")

    fun maskedLinks(payload: JsonNode): List<String> = rawTexts(payload).flatMap { text -> maskedLink.findAll(text).map { it.value }.toList() }

    fun colorOf(payload: JsonNode): Long? = embeds(payload).firstOrNull()?.path("color")?.takeIf { it.isIntegralNumber }?.asLong()
}

/** 슬랙 인커밍 웹훅 본문을 읽는 도구 */
object SlackLook {
    fun blocks(payload: JsonNode) = DiscordLook.items(payload.path("blocks"))

    /** 블록 안의 모든 글자 객체({type, text}) */
    fun textObjects(payload: JsonNode): List<JsonNode> {
        val found = mutableListOf<JsonNode>()
        fun walk(node: JsonNode) {
            if (node.isObject) {
                val type = node.path("type").asString()
                if ((type == "plain_text" || type == "mrkdwn") && node.path("text").isString) found.add(node)
                node.properties().forEach { walk(it.value) }
            } else if (node.isArray) {
                DiscordLook.items(node).forEach { walk(it) }
            }
        }
        walk(payload.path("blocks"))
        return found
    }

    fun unescape(text: String) = text.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    /** 사람이 보는 블록의 글(무력화를 풀어서) */
    fun visibleBlockText(payload: JsonNode): String = HtmlLook.collapse(textObjects(payload).joinToString("\n") { unescape(it.path("text").asString()) })

    /**
     * mrkdwn 글(그리고 대체 text)에 제어 문법이 남지 않았다 — 공식 문서: `&` `<` `>` 는 `&amp;` `&lt;` `&gt;` 로.
     * 날 `<` `>` 가 없고, `&` 는 그 셋의 엔티티로만 있다.
     */
    fun controlLeftovers(text: String): List<String> {
        val found = mutableListOf<String>()
        if (text.contains('<')) found += "<"
        if (text.contains('>')) found += ">"
        if (Regex("&(?!(amp|lt|gt);)").containsMatchIn(text)) found += "&"
        return found
    }

    /**
     * 블록의 모든 mrkdwn 글 객체(section 의 text · fields 의 칸 · context 의 요소)가 `verbatim: true` 다 —
     * 공식 문서(https://docs.slack.dev/messaging/formatting-message-text): 기본(verbatim false)에서는 맨 글자 `@here` · `@channel` ·
     * `@everyone` · `#채널` 이 실제 멘션 · 링크로 풀린다. `& < >` 무력화만으로는 막히지 않는다.
     */
    fun assertMrkdwnVerbatim(payload: JsonNode, label: String) {
        val mrkdwn = textObjects(payload).filter { it.path("type").asString() == "mrkdwn" }
        for (textObject in mrkdwn) {
            val verbatim = textObject.path("verbatim")
            assertTrue(verbatim.isBoolean && verbatim.asBoolean(), "$label: mrkdwn 글 객체에 verbatim: true 가 없다(맨 글자 멘션이 풀린다): $textObject")
        }
    }

    fun mrkdwnTexts(payload: JsonNode): List<String> =
        textObjects(payload).filter { it.path("type").asString() == "mrkdwn" }.map { it.path("text").asString() }

    /** 공식 문서의 한도(blocks 50개 · header 150자 plain_text · section text 1~3000자 · fields 10개 · 칸 2000자 · 대체 text 4000자 권장) */
    fun assertWithinLimits(payload: JsonNode, label: String) {
        val blocks = blocks(payload)
        assertTrue(blocks.size in 1..50, "$label: blocks 가 1~50개가 아니다: ${blocks.size}")
        val text = payload.path("text")
        assertTrue(text.isString && text.asString().isNotBlank(), "$label: 대체 text 가 없다: $payload")
        assertTrue(text.asString().length <= 4000, "$label: 대체 text 가 4000자를 넘는다: ${text.asString().length}")
        for (block in blocks) {
            when (block.path("type").asString()) {
                "header" -> {
                    assertEquals("plain_text", block.path("text").path("type").asString(), "$label: header 의 글은 plain_text 여야 한다")
                    val header = block.path("text").path("text").asString()
                    assertTrue(header.isNotEmpty() && header.length <= 150, "$label: header 가 비었거나 150자를 넘는다: ${header.length}")
                }
                "section" -> {
                    val sectionText = block.path("text")
                    val fields = DiscordLook.items(block.path("fields"))
                    assertTrue(!sectionText.isMissingNode || fields.isNotEmpty(), "$label: section 에 text 도 fields 도 없다")
                    if (!sectionText.isMissingNode) {
                        val value = sectionText.path("text").asString()
                        assertTrue(value.isNotEmpty() && value.length <= 3000, "$label: section text 가 비었거나 3000자를 넘는다: ${value.length}")
                    }
                    assertTrue(fields.size <= 10, "$label: section fields 가 10개를 넘는다: ${fields.size}")
                    fields.forEach { field ->
                        val value = field.path("text").asString()
                        assertTrue(value.isNotEmpty() && value.length <= 2000, "$label: section field 가 비었거나 2000자를 넘는다: ${value.length}")
                    }
                }
            }
        }
        for (textObject in textObjects(payload)) {
            val value = textObject.path("text").asString()
            assertTrue(value.isNotEmpty() && value.length <= 3000, "$label: 글자 객체가 비었거나 3000자를 넘는다: ${value.length}")
        }
    }
}

/** 알림을 만드는 실제 일곱 곳의 제목 · 본문의 꼴(main 의 문자열 틀 그대로) — 바깥에서 온 글 자리에 [hostile] 을 넣는다 */
object NotificationKinds {
    /** 다른 서버 · 감시 대상이 보낸 글에 실릴 수 있는 것 */
    const val HOSTILE = "status 503 @channel <script>alert(1)</script> <img src=x onerror=alert(1)> \"q\" & </td> " +
        "<a href=\"javascript:alert(1)\">y</a> [x](http://evil.example/a) @everyone @here <@123> <!channel>"

    /** 보이는 글에 그대로(무력화된 글자로) 남아야 할 조각 */
    val HOSTILE_PIECES = listOf("<script>alert(1)</script>", "<img src=x onerror=alert(1)>", "\"q\" & </td>", "@everyone", "<!channel>")
}
