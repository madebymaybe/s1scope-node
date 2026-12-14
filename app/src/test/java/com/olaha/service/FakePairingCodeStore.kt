package com.olaha.service

/** In-memory [PairingCodeStore] with optional write failures. */
class FakePairingCodeStore(
    var code: String? = null,
    var legacyUsed: Boolean = false,
    var failWrites: Boolean = false
) : PairingCodeStore {
    val writes = mutableListOf<String>()

    override fun readCode(): String? = code

    override fun readLegacyUsed(): Boolean = legacyUsed

    override fun write(code: String): Boolean {
        if (failWrites) return false
        this.code = code
        legacyUsed = false
        writes += code
        return true
    }
}
