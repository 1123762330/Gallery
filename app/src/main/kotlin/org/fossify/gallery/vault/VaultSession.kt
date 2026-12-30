package org.fossify.gallery.vault

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory only session cache for unlocked vault keys.
 * Cleared immediately when locking or leaving vault to background.
 */
object VaultSession {
    private val unlockedKeys = ConcurrentHashMap<String, UnlockedVaultKey>()

    fun put(key: UnlockedVaultKey) {
        unlockedKeys[key.vaultId] = key
    }

    fun get(vaultId: String): UnlockedVaultKey? = unlockedKeys[vaultId]

    fun isUnlocked(vaultId: String): Boolean = unlockedKeys.containsKey(vaultId)

    fun lockVault(vaultId: String) {
        unlockedKeys.remove(vaultId)
    }

    fun lockAll() {
        unlockedKeys.clear()
    }
}
