package com.stmini.app.di

import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.SecretStore
import java.util.concurrent.ConcurrentHashMap

/** In-memory placeholder until the Android Keystore-backed adapter is added in Phase 3. */
class InMemorySecretStore : SecretStore {
    private val secrets = ConcurrentHashMap<String, SecretMaterial>()

    override suspend fun get(ref: String): SecretMaterial? = secrets[ref]

    override suspend fun put(ref: String, secret: SecretMaterial) {
        require(ref.isNotBlank()) { "Secret reference must not be blank" }
        secrets[ref] = secret
    }

    override suspend fun delete(ref: String) {
        secrets.remove(ref)
    }

    override suspend fun has(ref: String): Boolean = secrets.containsKey(ref)
}
