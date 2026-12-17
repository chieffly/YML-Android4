package com.korenskoy.yandexmusic.legacy

import android.os.Build
import java.io.DataInputStream
import java.io.FileInputStream
import java.security.Provider
import java.security.SecureRandom
import java.security.SecureRandomSpi

internal object LegacyEntropy {
    val random: SecureRandom by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) SecureRandom() else KernelSecureRandom()
    }

    fun bytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    private class KernelSecureRandom : SecureRandom(KernelRandomSpi(), KernelProvider)

    @Suppress("DEPRECATION")
    private object KernelProvider : Provider("YmlKernelEntropy", 1.0, "Android kernel random source")

    /** Jelly Bean's JCA PRNG may be improperly seeded. Read directly from the kernel. */
    private class KernelRandomSpi : SecureRandomSpi() {
        override fun engineSetSeed(seed: ByteArray) = Unit

        override fun engineNextBytes(bytes: ByteArray) {
            DataInputStream(FileInputStream("/dev/urandom")).use { it.readFully(bytes) }
        }

        override fun engineGenerateSeed(size: Int): ByteArray = ByteArray(size).also(::engineNextBytes)
    }
}
