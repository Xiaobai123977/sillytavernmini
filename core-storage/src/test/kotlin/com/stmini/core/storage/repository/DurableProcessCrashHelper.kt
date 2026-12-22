package com.stmini.core.storage.repository

import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.model.IdGenerator
import com.stmini.core.model.PresetId
import com.stmini.core.storage.store.BlobFaultInjector
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import java.io.File

object DurableProcessCrashHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2)
        val directory = File(args[0])
        val crashPoint = args[1]
        val clock = object : Clock {
            override fun nowEpochMs(): Long = System.currentTimeMillis()
        }
        val store = RecoverableBlobStore(directory, clock, BlobFaultInjector { point ->
            if (point == crashPoint) Runtime.getRuntime().halt(99)
        })
        val runner = JvmAssetTransactionRunner()
        val characters = JvmCharacterRepository(store, clock, FixedIds(), transactionRunner = runner)
        val settings = JvmSettingsRepository(store, runner)
        runBlocking {
            val result = runner.inTransaction {
                val character = characters.create("Crash character", emptyMap())
                val setting = settings.setActivePreset(PresetId("crash-preset"))
                when {
                    character is DomainResult.Err -> character
                    setting is DomainResult.Err -> setting
                    else -> DomainResult.Ok(Unit)
                }
            }
            check(result is DomainResult.Ok) { result.toString() }
        }
    }

    private class FixedIds : IdGenerator {
        override fun nextId(prefix: String): String = "$prefix-crash"
        override fun nextToken(bytes: Int): String = "token"
    }
}
