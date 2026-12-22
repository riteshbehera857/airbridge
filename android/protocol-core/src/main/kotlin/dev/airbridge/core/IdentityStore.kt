package dev.airbridge.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64

/** Keeps the password that encrypts the identity file. */
interface IdentityPasswordStore {
    /** Returns null when no password is stored. */
    fun read(): String?

    /** Returns true only once [password] is on disk. */
    fun write(password: String): Boolean
}

/** Loads this device's long-term identity from [file], or creates it on first use. */
class IdentityStore(
    private val file: Path,
    private val passwords: IdentityPasswordStore
) {
    /**
     * Returns the stored identity, or creates and saves one when nothing is stored.
     *
     * Paired Macs pin this identity, so any other failure throws and leaves the file and its
     * password alone: [DeviceIdentityException] when the file can't be used, and otherwise the
     * error that stopped it from being read or saved. A damaged file is kept too: it may have
     * been written by a newer version.
     */
    fun loadOrCreate(): DeviceIdentity {
        val stored = try {
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            return create()
        }
        val password = passwords.read()
            ?: throw DeviceIdentityException("the password for the identity file is missing")
        return DeviceIdentity.fromPkcs12(stored, password.toCharArray())
    }

    private fun create(): DeviceIdentity {
        val created = DeviceIdentity.generate()
        val password = newPassword()
        // The file is useless without its password, so the password has to be on disk first.
        if (!passwords.write(password)) {
            throw IOException("could not save the password for the identity file")
        }
        created.savePkcs12(file, password.toCharArray())
        return created
    }

    private fun newPassword(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getEncoder().encodeToString(bytes)
    }
}
