package com.nodehost.files

import android.system.Os
import android.system.OsConstants.*
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID

internal object FilePayload {
    const val EDIT_LIMIT = 512 * 1024
    const val MAX_EDIT_LIMIT = 2 * 1024 * 1024
    fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

    fun bytes(file: File, limit: Int): ByteArray = ProjectPathResolver.read(file).use { input ->
        val size = Os.fstat(input.fd).st_size
        if (size > limit) fail("FILE_TOO_LARGE", "This file exceeds the ${limit / 1024} KiB limit.")
        val first = prefix(input, size.toInt() + 1)
        if (first.size <= size) return@use first
        val rest = prefix(input, limit + 1 - first.size)
        if (first.size + rest.size > limit) fail("FILE_TOO_LARGE", "This file exceeds the ${limit / 1024} KiB limit.")
        first + rest
    }

    fun prefix(input: InputStream, limit: Int): ByteArray {
        val data = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val count = input.read(data, size, limit - size)
            if (count < 0) break
            size += count
        }
        return if (size == limit) data else data.copyOf(size)
    }

    fun encode(text: String): ByteArray = try {
        val bytes = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        ByteArray(bytes.remaining()).also(bytes::get)
    } catch (_: CharacterCodingException) {
        fail("FILE_ENCODING_UNSUPPORTED", "The document contains an invalid Unicode character.")
    }

    fun decode(data: ByteArray): String {
        if (data.size >= 2 && (data[0] == 0xff.toByte() && data[1] == 0xfe.toByte() ||
                data[0] == 0xfe.toByte() && data[1] == 0xff.toByte()))
            fail("FILE_ENCODING_UNSUPPORTED", "UTF-16 editing is unavailable.")
        if (data.any { it == 0.toByte() || it in 1..8 || it in 14..31 })
            fail("FILE_BINARY", "This file contains binary data.")
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        } catch (_: CharacterCodingException) {
            fail("FILE_ENCODING_UNSUPPORTED", "This file is not valid UTF-8.")
        }
    }

    fun stage(parent: File, writer: (FileOutputStream) -> Unit): File {
        val temp = File(parent, ".nh-${UUID.randomUUID()}")
        val fd = Os.open(temp.path, O_WRONLY or O_CREAT or O_EXCL or O_NOFOLLOW or O_CLOEXEC, 0x180)
        try {
            FileOutputStream(fd).use {
                writer(it)
                it.flush()
                Os.fsync(fd)
            }
            return temp
        } catch (error: Throwable) {
            temp.delete()
            throw error
        } finally {
            if (fd.valid()) Os.close(fd)
        }
    }

    fun stream(input: InputStream, output: java.io.OutputStream, checkpoint: (Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            checkpoint(count)
            output.write(buffer, 0, count)
        }
    }

    fun replace(temp: File, target: File) = Os.rename(temp.path, target.path)

    fun publish(temp: File, target: File) {
        // Android app UIDs cannot reliably create hard links. Reserve an unused
        // name with O_EXCL, then publish the fully written file by rename.
        val fd = Os.open(target.path, O_WRONLY or O_CREAT or O_EXCL or O_NOFOLLOW or O_CLOEXEC, 0x180)
        val reservation = try { Os.fstat(fd) } finally { Os.close(fd) }
        fun ours(): Boolean {
            val current = ProjectPathResolver.stat(target)
            return current != null && current.st_dev == reservation.st_dev && current.st_ino == reservation.st_ino &&
                current.st_size == 0L && ProjectPathResolver.regular(current)
        }
        try {
            if (!ours()) fail("FILE_CONFLICT", "The destination changed during publication.")
            replace(temp, target)
        } catch (error: Exception) {
            if (ours()) runCatching { java.nio.file.Files.deleteIfExists(target.toPath()) }
            throw error
        }
    }
}
