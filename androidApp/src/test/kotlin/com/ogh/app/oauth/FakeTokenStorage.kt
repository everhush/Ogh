package com.ogh.app.oauth

/**
 * Models Android's SharedPreferences: every edit is applied in memory first, even when its
 * commit then fails, and each successful commit writes the whole in-memory state to disk.
 * [restarted] is a new process reading only what reached disk.
 */
internal class FakeTokenStorage(
    onDisk: Map<String, String> = emptyMap(),
    /**
     * Puts the previous values of a failed write back in memory, as [AndroidKeystoreTokenStorage]
     * does, instead of leaving them there for the next commit.
     */
    val undoFailedCommits: Boolean = false,
) : TokenStorage {
    private val disk = onDisk.toMutableMap()
    private val memory = onDisk.toMutableMap()
    var failEncryption = false
    /** How many of the next commits fail. */
    var commitsToFail = 0
    /** Runs at the start of each commit, to act while a write is in progress. */
    var beforeCommit: (() -> Unit)? = null
    /** Names whose value cannot be decrypted, so reading them throws. */
    val unreadable = mutableSetOf<String>()

    fun restarted() = FakeTokenStorage(disk, undoFailedCommits)

    fun keys(): Set<String> = disk.keys

    /** How many of the next writes throw before changing anything, as a failed encryption does. */
    var writesToThrow = 0

    override fun writeAll(values: Map<String, String?>): Boolean {
        if (failEncryption) throw IllegalStateException("Test encryption error")
        if (writesToThrow > 0) {
            writesToThrow -= 1
            throw IllegalStateException("Test encryption error")
        }
        return commitOrUndo(values)
    }

    private fun commitOrUndo(values: Map<String, String?>): Boolean {
        val previous = values.keys.associateWith { memory[it] }
        apply(values)
        val committed = commit()
        if (!committed && undoFailedCommits) apply(previous)
        return committed
    }

    private fun apply(values: Map<String, String?>) {
        for ((name, value) in values) {
            if (value == null) memory.remove(name) else memory[name] = value
        }
    }

    override fun read(name: String): String? {
        if (name in unreadable && name in memory) throw IllegalStateException("Test decryption error")
        return memory[name]
    }

    override fun names(): Set<String> = memory.keys.toSet()

    /** Makes the [n]th commit from now, and the [failures] - 1 commits after it, fail. */
    fun failFromCommit(n: Int, failures: Int) {
        var seen = 0
        beforeCommit = {
            seen += 1
            if (seen == n) {
                beforeCommit = null
                commitsToFail = failures
            }
        }
    }

    override fun removeAll(names: List<String>): Boolean = commitOrUndo(names.associateWith { null })

    private fun commit(): Boolean {
        beforeCommit?.invoke()
        if (commitsToFail > 0) {
            commitsToFail -= 1
            return false
        }
        disk.clear()
        disk.putAll(memory)
        return true
    }
}

/** Discards token store logging in tests. */
internal object SilentTokenLog : TokenLog {
    override fun info(message: String) = Unit
    override fun error(message: String, error: Throwable) = Unit
}
