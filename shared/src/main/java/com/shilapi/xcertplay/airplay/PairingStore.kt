package com.shilapi.xcertplay.airplay

import java.util.concurrent.ConcurrentHashMap

/** Store of paired controllers keyed by their long-term Ed25519 public key. */
class PairingStore(private val onSave: ((String, ByteArray) -> Unit)? = null) {
    private val entries = ConcurrentHashMap<String, ByteArray>()

    fun save(identifier: String, longTermPublicKey: ByteArray) {
        val copy = longTermPublicKey.copyOf()
        entries[identifier] = copy
        onSave?.invoke(identifier, copy)
    }

    /** Populates an already-persisted key into memory without triggering [onSave]. */
    fun load(identifier: String, longTermPublicKey: ByteArray) {
        entries[identifier] = longTermPublicKey.copyOf()
    }

    fun get(identifier: String): ByteArray? = entries[identifier]?.copyOf()

    fun clear() = entries.clear()
}
