package com.chargekg.app.car

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** Ключ, которым приложение представляется отладке машины. */
interface AdbKey {
    val public: RSAPublicKey

    /** Подпись PKCS#1 v1.5 без хеширования: данные уже подготовлены. */
    fun sign(data: ByteArray): ByteArray
}

/** Отладка в машине выключена. */
class AdbOffException(cause: Throwable) : IOException(cause)

/** Владелец ещё не разрешил доступ или отказал. */
class AdbDeniedException : IOException("отладка не разрешена")

/**
 * Клиент отладки Android (ADB) к самому устройству, на котором запущено
 * приложение: другого пути к данным машины у обычного приложения нет.
 *
 * Протокол: github.com/aosp-mirror/platform_system_core/blob/master/adb/protocol.txt
 * Соединение держится открытым: на каждое новое система показывала бы
 * уведомление. Методы блокирующие и не потокобезопасные.
 */
class AdbShell(
    private val key: AdbKey,
    private val port: Int = 5555,
    private val replyMs: Int = 5_000,
    private val askMs: Int = 60_000,
) {
    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private var socket: Socket? = null
    private lateinit var input: DataInputStream
    private var streamId = 0

    /**
     * Выполнить команду. [ask] — можно показать владельцу системный вопрос о
     * доступе. Ключ, которому машина уже доверяет, проходит без вопроса.
     */
    fun run(command: String, ask: Boolean): String = try {
        if (socket == null) connect(ask)
        shell(command)
    } catch (e: Exception) {
        // Не только обрыв: сбой подписи тоже оставляет соединение на полпути.
        close()
        throw e
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun connect(ask: Boolean) {
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", port), replyMs)
        } catch (e: IOException) {
            runCatching { s.close() }
            throw AdbOffException(e)
        }
        socket = s
        s.tcpNoDelay = true
        s.soTimeout = replyMs
        input = DataInputStream(s.getInputStream().buffered())

        send(CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
        var signed = false
        var asked = false
        while (true) {
            val m = try {
                receive()
            } catch (e: SocketTimeoutException) {
                // На вопрос не ответили — для нас это то же, что отказ.
                throw if (asked) AdbDeniedException() else e
            } catch (e: EOFException) {
                throw if (asked) AdbDeniedException() else e
            }
            when {
                m.command == CNXN -> {
                    s.soTimeout = replyMs
                    return
                }
                m.command != AUTH || m.arg0 != AUTH_TOKEN -> throw IOException("неизвестный ответ отладки")
                !signed -> {
                    signed = true
                    send(AUTH, AUTH_SIGNATURE, 0, key.sign(SHA1_PREFIX + m.data))
                }
                !ask || asked -> throw AdbDeniedException()
                else -> {
                    asked = true
                    s.soTimeout = askMs
                    send(AUTH, AUTH_PUBLIC_KEY, 0, encode(key.public).toByteArray())
                }
            }
        }
    }

    private fun shell(command: String): String {
        val id = ++streamId
        send(OPEN, id, 0, "shell:$command\u0000".toByteArray())
        val out = StringBuilder()
        while (true) {
            val m = receive()
            // Хвост прежней команды: её поток уже закрыт.
            if (m.arg1 != id) continue
            when (m.command) {
                WRTE -> {
                    out.append(String(m.data))
                    send(OKAY, id, m.arg0)
                }
                CLSE -> {
                    send(CLSE, id, m.arg0)
                    return out.toString()
                }
            }
        }
    }

    private fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val packet = ByteBuffer.allocate(HEADER + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1)
            .putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(command.inv())
            .put(data)
        val out = (socket ?: throw IOException("нет соединения")).getOutputStream()
        out.write(packet.array())
        out.flush()
    }

    private fun receive(): Message {
        val head = ByteArray(HEADER)
        input.readFully(head)
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val arg0 = b.int
        val arg1 = b.int
        val size = b.int
        if (size !in 0..MAX_REPLY) throw IOException("слишком длинный ответ отладки")
        return Message(command, arg0, arg1, ByteArray(size).also { input.readFully(it) })
    }

    companion object {
        private const val CNXN = 0x4e584e43
        private const val AUTH = 0x48545541
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val CLSE = 0x45534c43
        private const val WRTE = 0x45545257
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_PUBLIC_KEY = 3
        private const val VERSION = 0x01000000
        private const val MAX_DATA = 4096
        private const val MAX_REPLY = 1 shl 20
        private const val HEADER = 24

        /** Отладка присылает двадцать байт и проверяет их подпись как SHA-1. */
        private val SHA1_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        private const val WORDS = 64

        /** Открытый ключ в формате Android: модуль и заготовки для умножения Монтгомери. */
        internal fun encode(key: RSAPublicKey): String {
            val n = key.modulus
            val word = BigInteger.ONE.shiftLeft(32)
            val out = ByteBuffer.allocate(4 + 4 + WORDS * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(WORDS)
                .putInt(word.subtract(n.modInverse(word)).toInt())
                .put(littleEndian(n))
                .put(littleEndian(BigInteger.ONE.shiftLeft(WORDS * 32 * 2).mod(n)))
                .putInt(key.publicExponent.toInt())
            return Base64.getEncoder().encodeToString(out.array()) + " ChargeKG\u0000"
        }

        private fun littleEndian(value: BigInteger): ByteArray {
            val big = value.toByteArray()
            return ByteArray(WORDS * 4) { i -> big.getOrElse(big.size - 1 - i) { 0 } }
        }
    }
}
