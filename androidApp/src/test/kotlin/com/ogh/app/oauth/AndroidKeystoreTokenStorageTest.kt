package com.ogh.app.oauth

import android.content.SharedPreferences
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The account store and the destination list share one preferences file, and Android writes the
 * whole in-memory file with every commit or apply, also one whose own commit failed before.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidKeystoreTokenStorageTest {

    /**
     * Review comment 5079459939 (CodeRabbit, 5c8b834): a replacement sign-in whose commit fails,
     * and whose write-back throws, is never stored by a later write of the destination list, so
     * a restart still has the earlier account, its switch Off, and no trace of the replacement.
     */
    @Test
    fun failedCommit_isNeverStoredByAnotherWriterOfTheFile() = runTest {
        for (provider in StreamingProvider.entries) {
            val file = FakePreferences()
            val cipher = FakeCipher()
            val tokens = tokenManager(AndroidKeystoreTokenStorage(file, cipher))
            val earlier = ProviderAccount(provider, "a1", "r1", 1L, channelId = "c1")
            assertTrue(tokens.saveNewSignIn(earlier))
            tokens.destinationSwitches().setEnabled(provider, earlier.signInId, false)

            // The replacement's commit fails, then writing the earlier value back cannot encrypt.
            file.commitsToFail = 1
            file.onCommit = { cipher.failing = true }
            val replacement = ProviderAccount(provider, "a2", "r2", 1L, channelId = "c2")
            assertFalse(tokens.saveNewSignIn(replacement))
            cipher.failing = false
            file.onCommit = null

            // The destination list is written to the same file, as removing a row does.
            AndroidKeystoreTokenStorage(file, cipher).write("manual_destinations_v1", "[]")

            val restarted = tokenManager(AndroidKeystoreTokenStorage(file.restarted(), cipher))
            assertEquals(earlier, restarted.getAccount(provider), provider.name)
            assertEquals(false, restarted.stateOf(provider).accountSwitch?.enabled, provider.name)
            assertNull(restarted.tokensToRevoke(provider, replacement.signInId), provider.name)
        }
    }

    /**
     * Review comment 5079459939 follow-up (CodeRabbit 5079777039): the account state has a file
     * of its own, so a destination write that lands while a replacement's commit is failing,
     * before any rollback, never stores the replacement, also when the process dies right then
     * or the rollback cannot encrypt. The shared file holds no account state.
     */
    @Test
    fun destinationWriteBeforeRollback_neverStoresTheReplacement() = runTest {
        for (provider in StreamingProvider.entries) {
            for (death in listOf(true, false)) {
                val stateFile = FakePreferences()
                val sharedFile = FakePreferences()
                val cipher = FakeCipher()
                val tokens = TokenManager(
                    AndroidKeystoreTokenStorage(stateFile, cipher),
                    StandardTestDispatcher(testScheduler),
                    SilentTokenLog,
                    AndroidKeystoreTokenStorage(sharedFile, cipher),
                )
                val destinations = AndroidKeystoreTokenStorage(sharedFile, cipher)
                val earlier = ProviderAccount(provider, "a1", "r1", 1L, channelId = "c1")
                assertTrue(tokens.saveNewSignIn(earlier))
                tokens.destinationSwitches().setEnabled(provider, earlier.signInId, false)

                var afterDeath: Pair<FakePreferences, FakePreferences>? = null
                stateFile.commitsToFail = 1
                stateFile.onCommit = {
                    stateFile.onCommit = null
                    // The destination list is written while the commit fails, before rollback.
                    destinations.write("manual_destinations_v1", "[]")
                    if (death) afterDeath = stateFile.restarted() to sharedFile.restarted()
                    cipher.failing = true
                }
                val replacement = ProviderAccount(provider, "a2", "r2", 1L, channelId = "c2")
                assertFalse(tokens.saveNewSignIn(replacement))
                cipher.failing = false
                destinations.write("manual_destinations_v1", "[1]")

                val (state, shared) = afterDeath ?: (stateFile.restarted() to sharedFile.restarted())
                val restarted = TokenManager(
                    AndroidKeystoreTokenStorage(state, cipher),
                    StandardTestDispatcher(testScheduler),
                    SilentTokenLog,
                    AndroidKeystoreTokenStorage(shared, cipher),
                )
                val label = "${provider.name} death=$death"
                assertEquals(earlier, restarted.getAccount(provider), label)
                assertEquals(false, restarted.stateOf(provider).accountSwitch?.enabled, label)
                assertNull(restarted.tokensToRevoke(provider, replacement.signInId), label)
                assertTrue(shared.all.keys.none { it.startsWith("provider_state_") }, label)
            }
        }
    }

    /**
     * The state an earlier build kept in the shared file moves into the account state's own file
     * once, with the next commit, and is then removed from the shared file; until then it is read
     * from there, so nothing is lost by a restart in between.
     */
    @Test
    fun stateInTheSharedFile_movesToItsOwnFileOnce() = runTest {
        val sharedFile = FakePreferences()
        val cipher = FakeCipher()
        val oneFile = tokenManager(AndroidKeystoreTokenStorage(sharedFile, cipher))
        val account = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L, channelId = "c1")
        assertTrue(oneFile.saveNewSignIn(account))
        oneFile.destinationSwitches().setEnabled(StreamingProvider.TWITCH, account.signInId, false)

        val stateFile = FakePreferences()
        fun open(state: FakePreferences, shared: FakePreferences) = TokenManager(
            AndroidKeystoreTokenStorage(state, cipher),
            StandardTestDispatcher(testScheduler),
            SilentTokenLog,
            AndroidKeystoreTokenStorage(shared, cipher),
        )
        val beforeCommit = open(stateFile.restarted(), sharedFile.restarted())
        assertEquals(account, beforeCommit.getAccount(StreamingProvider.TWITCH))
        assertEquals(false, beforeCommit.stateOf(StreamingProvider.TWITCH).accountSwitch?.enabled)

        val moved = open(stateFile, sharedFile)
        val newer = ProviderAccount(StreamingProvider.YOUTUBE, "y1", "ry1", 1L, channelId = "U1")
        assertTrue(moved.saveNewSignIn(newer))
        // The next commit of each provider writes its state here and removes it from the shared file.
        moved.destinationSwitches().setEnabled(StreamingProvider.TWITCH, account.signInId, false)
        assertTrue(stateFile.restarted().all.keys.contains("provider_state_TWITCH"))
        val restarted = open(stateFile.restarted(), sharedFile.restarted())
        assertEquals(account, restarted.getAccount(StreamingProvider.TWITCH))
        assertEquals(newer, restarted.getAccount(StreamingProvider.YOUTUBE))
        assertEquals(false, restarted.stateOf(StreamingProvider.TWITCH).accountSwitch?.enabled)
        assertTrue(sharedFile.restarted().all.keys.none { it.startsWith("provider_state_") })
    }

    /** A failed commit, of a write or a removal, leaves the previous values in memory. */
    @Test
    fun failedCommit_leavesThePreviousValuesInMemory() {
        val file = FakePreferences()
        val storage = AndroidKeystoreTokenStorage(file, FakeCipher())
        assertTrue(storage.writeAll(mapOf("a" to "1", "b" to "2")))

        file.commitsToFail = 1
        assertFalse(storage.writeAll(mapOf("a" to "3", "b" to null, "c" to "4")))
        assertEquals("1", storage.read("a"))
        assertEquals("2", storage.read("b"))
        assertNull(storage.read("c"))

        file.commitsToFail = 1
        assertFalse(storage.removeAll(listOf("a")))
        assertEquals("1", storage.read("a"))

        storage.write("other", "x")
        val restarted = AndroidKeystoreTokenStorage(file.restarted(), FakeCipher())
        assertEquals("1", restarted.read("a"))
        assertEquals("2", restarted.read("b"))
        assertNull(restarted.read("c"))
    }

    private fun TestScope.tokenManager(storage: TokenStorage) =
        TokenManager(storage, StandardTestDispatcher(testScheduler), SilentTokenLog)

    private class FakeCipher : TokenCipher {
        var failing = false

        override fun encrypt(value: String): String {
            if (failing) throw IllegalStateException("Test encryption error")
            return "enc:$value"
        }

        override fun decrypt(encoded: String): String = encoded.removePrefix("enc:")
    }

    /**
     * SharedPreferences as Android implements it: an edit is applied in memory first, kept there
     * when its commit fails, and every commit or apply writes the whole memory to disk.
     */
    private class FakePreferences(onDisk: Map<String, String> = emptyMap()) : SharedPreferences {
        private val disk = onDisk.toMutableMap()
        private val memory = onDisk.toMutableMap()
        var commitsToFail = 0
        var onCommit: (() -> Unit)? = null

        fun restarted() = FakePreferences(disk)

        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = memory[key] ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = key in memory
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, String?>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                changes[key] = value
                return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String): SharedPreferences.Editor {
                changes[key] = null
                return this
            }
            override fun clear(): SharedPreferences.Editor = this

            override fun commit(): Boolean {
                applyToMemory()
                onCommit?.invoke()
                if (commitsToFail > 0) {
                    commitsToFail -= 1
                    return false
                }
                disk.clear()
                disk.putAll(memory)
                return true
            }

            override fun apply() {
                applyToMemory()
                disk.clear()
                disk.putAll(memory)
            }

            private fun applyToMemory() {
                for ((key, value) in changes) {
                    if (value == null) memory.remove(key) else memory[key] = value
                }
            }
        }
    }
}
