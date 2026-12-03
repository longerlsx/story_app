package com.longerlsx.storyapp.data.book

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

object FileHashCalculator {
    fun sha256(bytes: ByteArray): String = sha256(bytes.inputStream())

    internal fun sha256(input: InputStream, copyTo: OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
            copyTo?.write(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
