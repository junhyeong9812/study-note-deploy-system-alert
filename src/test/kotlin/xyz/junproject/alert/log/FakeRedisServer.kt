package xyz.junproject.alert.log

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** 가짜 Redis 가 연결마다 하는 일 */
enum class FakeRedisReply {
    /** 명령을 끝까지 읽고 스트림 항목 ID 로 답한다 */
    OK,
    /** 명령을 끝까지 읽고 `-ERR` 로 답한다 */
    ERROR,
    /** 명령을 끝까지 읽지만 답하지 않는다(연결은 열어 둔다) */
    SILENT,
    /** 연결은 받지만 아무것도 읽지 않는다 — 보내는 쪽의 쓰기가 막힌다 */
    NOT_READING,
    /** 명령을 끝까지 읽고 Redis 가 아닌 서비스처럼 답한다(`HTTP/1.1 400 Bad Request`) */
    NOT_REDIS,
}

/** 받은 RESP 배열 하나 — [declaredLengths] 는 `$<길이>` 에 적힌 값, [wellFormed] 는 길이만큼 읽은 뒤 `\r\n` 이 이어졌는지 */
data class ReceivedCommand(val arguments: List<String>, val declaredLengths: List<Int>, val wellFormed: Boolean)

/**
 * 테스트 안에서 여는 TCP 서버(루프백 · 0 번 포트) — 받은 연결 수 · 연결 시각 · 명령을 센다.
 * 닫으면 받은 연결을 모두 닫는다(막힌 쓰기를 풀어 준다).
 */
class FakeRedisServer(
    @Volatile var reply: FakeRedisReply = FakeRedisReply.OK,
    receiveBufferBytes: Int? = null,
    private val replyDelayMillis: Long = 0,
) : AutoCloseable {
    private val serverSocket = ServerSocket()
    private val acceptedSockets = CopyOnWriteArrayList<Socket>()
    val connectionTimes = CopyOnWriteArrayList<Long>()
    val commands = CopyOnWriteArrayList<ReceivedCommand>()
    val port: Int
    val url: String get() = "redis://127.0.0.1:$port"
    val connectionCount: Int get() = connectionTimes.size

    init {
        receiveBufferBytes?.let { serverSocket.receiveBufferSize = it }
        serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        port = serverSocket.localPort
        Thread({ acceptLoop() }, "fake-redis-accept-$port").apply { isDaemon = true; start() }
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val socket = runCatching { serverSocket.accept() }.getOrNull() ?: return
            connectionTimes.add(System.currentTimeMillis())
            acceptedSockets.add(socket)
            val mode = reply
            Thread({ handle(socket, mode) }, "fake-redis-connection-$port").apply { isDaemon = true; start() }
        }
    }

    private fun handle(socket: Socket, mode: FakeRedisReply) {
        if (mode == FakeRedisReply.NOT_READING) return
        runCatching {
            val input = BufferedInputStream(socket.getInputStream())
            commands.add(readCommand(input))
            if (replyDelayMillis > 0) Thread.sleep(replyDelayMillis)
            val output = socket.getOutputStream()
            when (mode) {
                FakeRedisReply.OK -> output.write("\$15\r\n1700000000000-0\r\n".toByteArray())
                FakeRedisReply.ERROR -> output.write("-ERR fake failure\r\n".toByteArray())
                FakeRedisReply.NOT_REDIS -> output.write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                else -> return
            }
            output.flush()
        }
    }

    private fun readCommand(input: InputStream): ReceivedCommand {
        val header = readLine(input)
        require(header.startsWith("*")) { "RESP 배열이 아니다: $header" }
        val count = header.substring(1).toInt()
        val arguments = mutableListOf<String>()
        val declaredLengths = mutableListOf<Int>()
        var wellFormed = true
        repeat(count) {
            val lengthLine = readLine(input)
            require(lengthLine.startsWith("$")) { "bulk string 이 아니다: $lengthLine" }
            val length = lengthLine.substring(1).toInt()
            declaredLengths.add(length)
            arguments.add(String(input.readNBytes(length), Charsets.UTF_8))
            if (input.read() != '\r'.code || input.read() != '\n'.code) wellFormed = false
        }
        return ReceivedCommand(arguments, declaredLengths, wellFormed)
    }

    private fun readLine(input: InputStream): String {
        val bytes = StringBuilder()
        while (true) {
            val next = input.read()
            require(next != -1) { "연결이 줄 중간에 끝났다" }
            if (next == '\r'.code) {
                input.read()
                return bytes.toString()
            }
            bytes.append(next.toChar())
        }
    }

    /** 조건이 참이 될 때까지 기다린다(최대 [limitMillis]) — 참이 되었는지를 돌려준다 */
    fun waitUntil(limitMillis: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + limitMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    override fun close() {
        runCatching { serverSocket.close() }
        acceptedSockets.forEach { runCatching { it.close() } }
    }
}
