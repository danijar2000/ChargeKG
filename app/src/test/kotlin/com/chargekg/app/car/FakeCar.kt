package com.chargekg.app.car

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Collections
import kotlin.concurrent.thread

/** Ключ без хранилища Android: на обычной Java его нет. */
class PlainKey : AdbKey {
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    override val public = pair.public as RSAPublicKey
    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("NONEwithRSA").run { initSign(pair.private); update(data); sign() }
}

/** Отладка машины: проверяет подпись, как настоящая, и отвечает [reply]. */
class FakeCar(private val key: AdbKey, @Volatile var trusted: Boolean, private val allow: Boolean = true) {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val commands: MutableList<String> = Collections.synchronizedList(ArrayList())

    @Volatile var asked = 0
    @Volatile var reply = ""

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching { server.accept().use { serve(it.getInputStream(), it.getOutputStream()) } }
        }
    }

    fun stop() = server.close()

    private fun serve(rawIn: java.io.InputStream, out: java.io.OutputStream) {
        val input = DataInputStream(rawIn)
        val token = ByteArray(20) { it.toByte() }
        fun send(command: String, a: Int, b: Int, data: ByteArray = ByteArray(0)) {
            val name = ByteBuffer.wrap(command.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
            out.write(
                ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN).putInt(name).putInt(a).putInt(b)
                    .putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(name.inv()).put(data).array()
            )
            out.flush()
        }
        while (true) {
            val head = ByteArray(24).also { input.readFully(it) }
            val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val name = String(head, 0, 4)
            b.int
            val arg0 = b.int
            b.int
            val data = ByteArray(b.int).also { input.readFully(it) }
            when (name) {
                "CNXN" -> send("AUTH", 1, 0, token)
                "AUTH" -> if (arg0 == 2) {
                    // SHA1withRSA от исходных данных здесь не проверить: присланы
                    // сами двадцать байт, поэтому сверяется готовая подпись.
                    val good = data.contentEquals(key.sign(PREFIX + token))
                    if (good && trusted) send("CNXN", 0x01000000, 4096) else send("AUTH", 1, 0, token)
                } else {
                    asked++
                    if (!allow) return
                    trusted = true
                    send("CNXN", 0x01000000, 4096)
                }
                "OPEN" -> {
                    commands += String(data).trimEnd('\u0000')
                    send("OKAY", 9, arg0)
                    // Ответ нарочно разрезан: так он приходит и по-настоящему.
                    val text = reply.toByteArray()
                    send("WRTE", 9, arg0, text.copyOf(text.size / 2))
                    send("WRTE", 9, arg0, text.copyOfRange(text.size / 2, text.size))
                    send("CLSE", 9, arg0)
                }
            }
        }
    }

    companion object {
        private val PREFIX = "3021300906052b0e03021a05000414".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun line(value: Int) = "Result: Parcel(00000000 %08x   '....')\n".format(value)

        fun answer(percent: Float, remain: Float, spent: Float, mileage: Int, range: Int = 355) =
            line(percent.toRawBits()) + line(remain.toRawBits()) + line(spent.toRawBits()) + line(mileage) + line(range)
    }
}
