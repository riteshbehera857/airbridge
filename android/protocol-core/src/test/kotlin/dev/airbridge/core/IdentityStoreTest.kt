package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Records writes and can refuse them, like SharedPreferences when the disk is full. */
private class FakePasswordStore(var value: String? = null) : IdentityPasswordStore {
    var refusesWrites = false
    var writeCount = 0
    var onWrite: () -> Unit = {}

    override fun read(): String? = value

    override fun write(password: String): Boolean {
        writeCount += 1
        onWrite()
        // SharedPreferences keeps the new value in memory even when it can't reach the disk.
        value = password
        return !refusesWrites
    }
}

class IdentityStoreTest {
    @TempDir
    lateinit var directory: Path

    private val file: Path get() = directory.resolve("identity.p12")

    private fun setPermissions(path: Path, permissions: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
    }

    /** Saves the identity a Mac is paired with, and returns it. */
    private fun savePairedIdentity(): DeviceIdentity =
        DeviceIdentity.generate().also { it.savePkcs12(file, PASSWORD.toCharArray()) }

    /** Loading must throw [T] and leave the identity file and the password as they were. */
    private inline fun <reified T : Throwable> assertLeftAlone(passwords: FakePasswordStore) {
        val bytes = Files.readAllBytes(file)
        val password = passwords.value

        val result = runCatching { IdentityStore(file, passwords).loadOrCreate() }

        assertArrayEquals(bytes, Files.readAllBytes(file), "the identity file was overwritten")
        assertEquals(password, passwords.value)
        assertEquals(0, passwords.writeCount)
        assertThrows<T> { result.getOrThrow() }
    }

    @Test
    fun `nothing stored creates an identity and saves it`() {
        val passwords = FakePasswordStore()
        passwords.onWrite = {
            assertFalse(Files.exists(file), "the password must be saved before the file")
        }
        val store = IdentityStore(file, passwords)

        val created = store.loadOrCreate()
        assertEquals(1, passwords.writeCount)

        val reloaded = store.loadOrCreate()
        assertEquals(created.deviceId, reloaded.deviceId)
        assertEquals(created.fingerprint, reloaded.fingerprint)
        assertEquals(1, passwords.writeCount)
    }

    @Test
    fun `an existing identity is returned unchanged`() {
        val paired = savePairedIdentity()
        val bytes = Files.readAllBytes(file)
        val passwords = FakePasswordStore(PASSWORD)

        val loaded = IdentityStore(file, passwords).loadOrCreate()

        assertEquals(paired.deviceId, loaded.deviceId)
        assertEquals(paired.fingerprint, loaded.fingerprint)
        assertArrayEquals(paired.privateKey.encoded, loaded.privateKey.encoded)
        assertArrayEquals(bytes, Files.readAllBytes(file))
        assertEquals(0, passwords.writeCount)
    }

    @Test
    fun `a file that can't be read is not overwritten`() {
        val paired = savePairedIdentity()
        val passwords = FakePasswordStore(PASSWORD)
        val store = IdentityStore(file, passwords)

        // Replacing the file would still succeed: that is what lost the pairing.
        setPermissions(file, "---------")
        val result = runCatching { store.loadOrCreate() }

        // Once it can be read again, the paired identity is still there.
        setPermissions(file, "rw-------")
        assertEquals(paired.fingerprint, store.loadOrCreate().fingerprint)
        assertEquals(0, passwords.writeCount)
        assertThrows<IOException> { result.getOrThrow() }
    }

    @Test
    fun `a damaged file is reported and not overwritten`() {
        savePairedIdentity()
        val valid = Files.readAllBytes(file)
        for (damaged in listOf(ByteArray(0), "not a p12".toByteArray(), valid.copyOf(valid.size / 2))) {
            Files.write(file, damaged)
            assertLeftAlone<DeviceIdentityException>(FakePasswordStore(PASSWORD))
        }
    }

    @Test
    fun `a wrong password is reported and the file is not overwritten`() {
        savePairedIdentity()
        assertLeftAlone<DeviceIdentityException>(FakePasswordStore("another password"))
    }

    @Test
    fun `a missing password is not replaced while an identity file exists`() {
        savePairedIdentity()
        assertLeftAlone<DeviceIdentityException>(FakePasswordStore())
    }

    @Test
    fun `no file is written until its password is saved`() {
        val passwords = FakePasswordStore().apply { refusesWrites = true }
        val store = IdentityStore(file, passwords)

        // The second try finds the unsaved password in memory and must not trust it.
        repeat(2) {
            assertThrows<IOException> { store.loadOrCreate() }
            assertFalse(Files.exists(file))
        }

        passwords.refusesWrites = false
        val created = store.loadOrCreate()
        assertEquals(created.fingerprint, store.loadOrCreate().fingerprint)
    }

    @Test
    fun `a new identity that can't be saved is an error, not a throwaway identity`() {
        val passwords = FakePasswordStore()
        setPermissions(directory, "r-x------")
        try {
            assertThrows<IOException> { IdentityStore(file, passwords).loadOrCreate() }
        } finally {
            setPermissions(directory, "rwx------")
        }
        // It got as far as saving, and left nothing behind.
        assertEquals(1, passwords.writeCount)
        assertEquals(0L, Files.list(directory).use { it.count() })
    }

    private companion object {
        const val PASSWORD = "paired-password"
    }
}
