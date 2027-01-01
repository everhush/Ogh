package com.ogh.app.oauth

/** Encrypted storage for OAuth account fields. */
internal interface TokenStorage {
    /**
     * Writes every value, removing names whose value is null, in one change that is on disk when
     * this returns true. When it returns false the change may still be applied in memory, as
     * Android's SharedPreferences does, and a later successful change can write it to disk. When
     * it throws, nothing is changed.
     */
    fun writeAll(values: Map<String, String?>): Boolean

    fun read(name: String): String?

    /** The names of every stored value, which are not secret; read at startup. */
    fun names(): Set<String>

    /**
     * Removes the names in one change that is on disk when this returns true; a false result is
     * uncertain in the same way as [writeAll].
     */
    fun removeAll(names: List<String>): Boolean
}
