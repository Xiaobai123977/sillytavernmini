package com.stmini.core.engine.stscript

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

data class StscriptInputRequest(
    val prompt: String,
    val defaultValue: String = "",
    val okButton: String = "OK",
    val placeholder: String? = null,
    val tooltip: String? = null,
    val rows: Int = 4,
    val large: Boolean = false,
    val wide: Boolean = false,
    val chatId: String? = null,
)

data class StscriptPopupRequest(
    val message: String,
    val header: String? = null,
    val okButton: String = "OK",
    val cancelButton: String? = null,
    val tooltip: String? = null,
    val large: Boolean = false,
    val wide: Boolean = false,
    val chatId: String? = null,
)

data class StscriptButtonLabel(val text: String, val tooltip: String? = null, val icon: String? = null)

data class StscriptButtonsRequest(
    val message: String,
    val labels: List<StscriptButtonLabel>,
    val multiple: Boolean = false,
    val chatId: String? = null,
)

enum class StscriptPopupResult(val code: Int) {
    CANCELLED(0),
    CONFIRMED(1),
    ;

    companion object {
        fun fromCode(code: Int): StscriptPopupResult = if (code == 1) CONFIRMED else CANCELLED
    }
}

/** Bridge implemented by the Android chat layer; every method has a safe non-UI default. */
interface StscriptUiHost {
    suspend fun input(request: StscriptInputRequest): String? = null
    suspend fun popup(request: StscriptPopupRequest): StscriptPopupResult? = null
    suspend fun buttons(request: StscriptButtonsRequest): List<String>? = null
    suspend fun setInput(text: String, chatId: String?) {}
    suspend fun echo(title: String?, message: String, severity: String, timeoutMs: Long?, chatId: String?) {}
    suspend fun background(value: String?, chatId: String?): String? = value
    suspend fun beep(chatId: String?) {}
    suspend fun clipboardGet(): String = ""
    suspend fun clipboardSet(text: String) {}
    suspend fun chatJump(chatId: String?, floor: Int) {}
    suspend fun chatReload(chatId: String?) {}
    suspend fun showPanels(chatId: String?) {}
    suspend fun pickIcon(chatId: String?): String? = null
    suspend fun setChatDisplayMode(mode: String, chatId: String?) {}
}

/**
 * Suspending UI interaction broker for browser/UI backed STscript commands.
 * When no host is attached, an immediate deterministic fallback answers instead of hanging.
 * A slow or broken host is bounded by [timeoutMs].
 */
class StscriptUiBroker(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    host: StscriptUiHost? = null,
) {
    @Volatile
    private var installedHost: StscriptUiHost? = host
    private val fallback: StscriptUiHost = FallbackUiHost()

    fun installHost(host: StscriptUiHost?) {
        installedHost = host
    }

    fun clearHost() {
        installedHost = null
        (fallback as FallbackUiHost).reset()
    }

    fun activeHost(): StscriptUiHost = installedHost ?: fallback

    fun hasInstalledHost(): Boolean = installedHost != null

    suspend fun input(request: StscriptInputRequest): String =
        invoke { it.input(request) } ?: ""

    suspend fun popup(request: StscriptPopupRequest): StscriptPopupResult =
        invoke { it.popup(request) } ?: StscriptPopupResult.CANCELLED

    suspend fun buttons(request: StscriptButtonsRequest): List<String> =
        invoke { it.buttons(request) }.orEmpty()

    suspend fun setInput(text: String, chatId: String?) {
        invokeUnit { it.setInput(text, chatId) }
    }

    suspend fun echo(title: String?, message: String, severity: String, timeoutMs: Long?, chatId: String?) {
        invokeUnit { it.echo(title, message, severity, timeoutMs, chatId) }
    }

    suspend fun background(value: String?, chatId: String?): String =
        invoke { it.background(value, chatId) } ?: ""

    suspend fun beep(chatId: String?) {
        invokeUnit { it.beep(chatId) }
    }

    suspend fun clipboardGet(): String = invoke { it.clipboardGet() } ?: ""

    suspend fun clipboardSet(text: String) {
        invokeUnit { it.clipboardSet(text) }
    }

    suspend fun chatJump(chatId: String?, floor: Int) {
        invokeUnit { it.chatJump(chatId, floor) }
    }

    suspend fun chatReload(chatId: String?) {
        invokeUnit { it.chatReload(chatId) }
    }

    suspend fun showPanels(chatId: String?) {
        invokeUnit { it.showPanels(chatId) }
    }

    suspend fun pickIcon(chatId: String?): String? = invoke { it.pickIcon(chatId) }

    suspend fun setChatDisplayMode(mode: String, chatId: String?) {
        invokeUnit { it.setChatDisplayMode(mode, chatId) }
    }

    private suspend fun <T> invoke(block: suspend (StscriptUiHost) -> T?): T? = try {
        withTimeoutOrNull(timeoutMs) { block(activeHost()) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    private suspend fun invokeUnit(block: suspend (StscriptUiHost) -> Unit) {
        try {
            withTimeoutOrNull(timeoutMs) { block(activeHost()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            Unit
        }
    }

    /** Deterministic headless fallback that never blocks the script runner. */
    class FallbackUiHost : StscriptUiHost {
        private val backgrounds = ConcurrentHashMap<String, String>()
        private val clipboard = java.util.concurrent.atomic.AtomicReference("")
        @Volatile
        var lastInput: String? = null
            private set
        @Volatile
        var lastEcho: String? = null
            private set
        @Volatile
        var lastBackground: String? = null
            private set
        @Volatile
        var beepCount: Int = 0
            private set

        override suspend fun input(request: StscriptInputRequest): String = request.defaultValue

        override suspend fun popup(request: StscriptPopupRequest): StscriptPopupResult =
            if (request.cancelButton == null) StscriptPopupResult.CONFIRMED else StscriptPopupResult.CANCELLED

        override suspend fun buttons(request: StscriptButtonsRequest): List<String> = emptyList()

        override suspend fun setInput(text: String, chatId: String?) {
            lastInput = text
        }

        override suspend fun echo(title: String?, message: String, severity: String, timeoutMs: Long?, chatId: String?) {
            lastEcho = message
        }

        override suspend fun background(value: String?, chatId: String?): String {
            val key = chatId.orEmpty()
            if (value == null) return backgrounds[key].orEmpty()
            if (value.isEmpty()) backgrounds.remove(key) else backgrounds[key] = value
            lastBackground = value
            return value
        }

        override suspend fun beep(chatId: String?) {
            beepCount += 1
        }

        override suspend fun clipboardGet(): String = clipboard.get()

        override suspend fun clipboardSet(text: String) {
            clipboard.set(text)
        }

        override suspend fun chatJump(chatId: String?, floor: Int) = Unit

        override suspend fun chatReload(chatId: String?) = Unit

        override suspend fun showPanels(chatId: String?) = Unit

        override suspend fun pickIcon(chatId: String?): String? = null

        @Volatile
        var chatDisplayMode: String = "flat"
            private set

        override suspend fun setChatDisplayMode(mode: String, chatId: String?) {
            chatDisplayMode = mode
        }

        fun reset() {
            backgrounds.clear()
            clipboard.set("")
            lastInput = null
            lastEcho = null
            lastBackground = null
            beepCount = 0
            chatDisplayMode = "flat"
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        val shared: StscriptUiBroker = StscriptUiBroker()
    }
}
