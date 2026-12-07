/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

@file:Suppress("unused", "UNUSED_PARAMETER")

package org.mozilla.fenix.safariplayer

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import mozilla.components.browser.state.state.SessionState
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.Engine
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtension
import mozilla.components.lib.state.ext.flowScoped
import mozilla.components.support.base.log.logger.Logger
import mozilla.components.support.ktx.kotlinx.coroutines.flow.filterChanged
import org.json.JSONObject

/**
 * Playback state reported by the Safari Player web extension content script.
 *
 * @property active Whether a supported <video> element is currently in fullscreen.
 * @property paused Whether the video is paused.
 * @property currentTime The current playback position in seconds.
 * @property duration The duration of the video in seconds, 0 when unknown.
 * @property playbackRate The current playback rate.
 * @property muted Whether the video is muted.
 * @property videoWidth The intrinsic video width in pixels.
 * @property videoHeight The intrinsic video height in pixels.
 */
data class SafariPlayerState(
    val active: Boolean = false,
    val paused: Boolean = true,
    val currentTime: Double = 0.0,
    val duration: Double = 0.0,
    val playbackRate: Float = 1f,
    val muted: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
)

/**
 * Bridge between the Safari Player web extension content script and the native
 * fullscreen player overlay.
 *
 * The built-in extension is installed once at application startup. A content
 * message handler is then registered for every browser session so that the
 * content script can connect a native messaging port the moment a video enters
 * fullscreen. Playback state flows into [state] and commands are sent back over
 * the active session port.
 */
object SafariPlayerBridge {

    private const val EXTENSION_ID = "safari-player@forkmaintainers.org"
    private const val EXTENSION_URL = "resource://android/assets/extensions/safari_player/"
    private const val MESSAGING_NAME = "safariPlayer"

    private const val ACTION_PLAY = "play"
    private const val ACTION_PAUSE = "pause"
    private const val ACTION_SEEK_TO = "seekTo"
    private const val ACTION_SEEK_BY = "seekBy"
    private const val ACTION_SCRUB_TO = "scrubTo"
    private const val ACTION_SCRUB_END = "scrubEnd"
    private const val ACTION_SET_RATE = "setRate"
    private const val ACTION_TOGGLE_MUTE = "toggleMute"

    private const val MAX_PENDING_COMMANDS = 8

    private val logger = Logger("SafariPlayerBridge")
    private val ports = ConcurrentHashMap<String, Port>()

    // The content script may report state before the host has announced the
    // active session (the store-driven fullscreen callback and the web
    // extension message race each other). Keep the latest message per session
    // so that it can be replayed once the session becomes active.
    private val lastMessages = ConcurrentHashMap<String, JSONObject>()

    // Commands issued before the native messaging port of the active session
    // was connected are queued and flushed on connect instead of being lost.
    private val pendingCommands = ConcurrentLinkedQueue<JSONObject>()

    private val _state = MutableStateFlow(SafariPlayerState())

    /** The current playback state of the fullscreen video, if any. */
    val state: StateFlow<SafariPlayerState> = _state.asStateFlow()

    // Signals from the content script that a scrub seek settled and the seek preview
    // should capture the freshly presented frame (once per settled target position).
    private val _scrubFrameRequests = MutableSharedFlow<Double>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Reports the settled scrub target whose frame should be captured for the preview. */
    val scrubFrameRequests: SharedFlow<Double> = _scrubFrameRequests.asSharedFlow()

    private var activeSessionId: String? = null
    private var extension: WebExtension? = null
    private var installed = false

    /**
     * Installs the built-in Safari Player extension and registers content message
     * handlers for existing and future browser sessions.
     *
     * Safe to call multiple times, subsequent calls are ignored.
     *
     * @param engine The engine the extension should be installed in.
     * @param store The browser store used to discover engine sessions.
     */
    fun install(engine: Engine, store: BrowserStore) {
        if (installed) {
            return
        }

        engine.installBuiltInWebExtension(
            id = EXTENSION_ID,
            url = EXTENSION_URL,
            onSuccess = { webExtension ->
                extension = webExtension
                installed = true
                logger.debug("Installed built-in extension $EXTENSION_ID")
                store.flowScoped(dispatcher = Dispatchers.Main) { flow ->
                    flow
                        .map { browserState ->
                            buildList<SessionState> {
                                addAll(browserState.tabs)
                                addAll(browserState.customTabs)
                            }
                        }
                        .filterChanged { session -> session.engineState.engineSession }
                        .collect { session ->
                            registerSession(session.id, session.engineState.engineSession)
                        }
                }
            },
            onError = { throwable ->
                logger.error("Failed to install built-in extension $EXTENSION_ID", throwable)
            },
        )
    }

    /**
     * Registers the content message handler for the given session if it has not
     * been registered yet.
     *
     * @param sessionId The browser session (tab) id.
     * @param engineSession The engine session the content script runs in.
     */
    fun registerSession(sessionId: String, engineSession: EngineSession?) {
        val session = engineSession ?: return
        val webExtension = extension ?: return
        if (webExtension.hasContentMessageHandler(session, MESSAGING_NAME)) {
            return
        }
        webExtension.registerContentMessageHandler(
            session,
            MESSAGING_NAME,
            SafariPlayerMessageHandler(sessionId),
        )
    }

    /**
     * Marks the provided session as the session owning the fullscreen player.
     *
     * Any state message already received for that session is replayed
     * immediately, which makes the overlay appear even when the web extension
     * was faster than the store driven fullscreen callback.
     *
     * @param sessionId The browser session (tab) id, or null when no player is active.
     */
    fun setActiveSession(sessionId: String?) {
        if (sessionId != activeSessionId) {
            pendingCommands.clear()
        }
        activeSessionId = sessionId
        // Only replay buffered state when the content script of that session
        // still has a live port; otherwise a stale message could resurrect
        // the overlay for a page that no longer plays a video.
        if (sessionId != null && ports[sessionId] != null) {
            lastMessages[sessionId]?.let { message -> applyMessage(message) }
        }
    }

    /** Mirrors a message received on a native messaging port into [state]. */
    fun onPortMessage(sessionId: String, message: Any) {
        val json = message as? JSONObject ?: return
        val messageType = json.optString("type")
        if (messageType == "activate" || messageType == "state") {
            lastMessages[sessionId] = json
        }
        if (sessionId != activeSessionId) {
            return
        }
        applyMessage(json)
    }

    private fun applyMessage(json: JSONObject) {
        val current = _state.value
        when (json.optString("type")) {
            "activate", "state" -> _state.value = current.updatedFrom(json)
            "deactivate" -> _state.value = SafariPlayerState()
            "scrubFrame" -> {
                val target = json.optDouble("target", Double.NaN)
                if (!target.isNaN()) {
                    _scrubFrameRequests.tryEmit(target)
                }
            }
            else -> Unit
        }
    }

    /** Registers the port connected by a content script of the given session. */
    fun onPortConnected(sessionId: String, port: Port) {
        ports[sessionId] = port
        if (sessionId != activeSessionId) {
            return
        }
        while (true) {
            val message = pendingCommands.poll() ?: break
            port.postMessage(message)
        }
    }

    /** Removes the port of the given session if it is still the known one. */
    fun onPortDisconnected(sessionId: String, port: Port) {
        val current = ports[sessionId]
        if (current === port) {
            ports.remove(sessionId)
            lastMessages.remove(sessionId)
            if (sessionId == activeSessionId) {
                _state.value = SafariPlayerState()
                pendingCommands.clear()
            }
        }
    }

    /** Clears the reported playback state. */
    fun reset() {
        _state.value = SafariPlayerState()
        pendingCommands.clear()
        lastMessages.clear()
    }

    /** Toggles between playing and pausing the fullscreen video. */
    fun togglePlay() {
        val action = if (_state.value.paused) ACTION_PLAY else ACTION_PAUSE
        sendCommand(action)
    }

    /** Seeks the fullscreen video to the provided position in seconds. */
    fun seekTo(seconds: Double) {
        sendCommand(ACTION_SEEK_TO, seconds)
    }

    /** Seeks the fullscreen video by the provided delta in seconds. */
    fun seekBy(seconds: Double) {
        sendCommand(ACTION_SEEK_BY, seconds)
    }

    /** Seeks the fullscreen video to the provided scrub target and requests a preview frame. */
    fun scrubTo(seconds: Double) {
        sendCommand(ACTION_SCRUB_TO, seconds)
    }

    /** Ends a scrub gesture and lets the content script resume playback if needed. */
    fun endScrub() {
        sendCommand(ACTION_SCRUB_END)
    }

    /** Sets the playback rate of the fullscreen video. */
    fun setRate(rate: Float) {
        sendCommand(ACTION_SET_RATE, rate.toDouble())
    }

    /** Toggles the mute state of the fullscreen video. */
    fun toggleMute() {
        sendCommand(ACTION_TOGGLE_MUTE)
    }

    private fun sendCommand(action: String, value: Double? = null) {
        val message = JSONObject()
            .put("type", "command")
            .put("action", action)
        if (value != null) {
            message.put("value", value)
        }

        val port = activeSessionId?.let { ports[it] }
        if (port == null) {
            pendingCommands.offer(message)
            while (pendingCommands.size > MAX_PENDING_COMMANDS) {
                pendingCommands.poll()
            }
            return
        }
        port.postMessage(message)
    }

    private fun SafariPlayerState.updatedFrom(json: JSONObject) = copy(
        active = true,
        paused = json.optBoolean("paused", paused),
        currentTime = json.optDouble("currentTime", currentTime),
        duration = json.optDouble("duration", duration),
        playbackRate = json.optDouble("playbackRate", playbackRate.toDouble()).toFloat(),
        muted = json.optBoolean("muted", muted),
        videoWidth = json.optInt("videoWidth", videoWidth),
        videoHeight = json.optInt("videoHeight", videoHeight),
    )
}

/** [MessageHandler] forwarding native messaging events into [SafariPlayerBridge]. */
private class SafariPlayerMessageHandler(
    private val sessionId: String,
) : MessageHandler {

    override fun onPortConnected(port: Port) {
        SafariPlayerBridge.onPortConnected(sessionId, port)
    }

    override fun onPortDisconnected(port: Port) {
        SafariPlayerBridge.onPortDisconnected(sessionId, port)
    }

    override fun onPortMessage(message: Any, port: Port) {
        SafariPlayerBridge.onPortMessage(sessionId, message)
    }
}
