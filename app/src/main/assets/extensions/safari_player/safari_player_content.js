/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/*
 * Iceraven Safari Player content script.
 *
 * Detects when a <video> element (or a container that wraps one) enters DOM
 * fullscreen, hides the page's own playback controls (and disables
 * Picture-in-Picture for that element), then reports playback state to the
 * native Safari-style player overlay through GeckoView native messaging and
 * receives playback commands from the native side.
 *
 * Performance notes:
 *  - State is driven by requestVideoFrameCallback where available. The frame
 *    callback provides mediaTime, so the script does not need to poll
 *    video.currentTime. A throttled timer is only used as a fallback for
 *    engines without requestVideoFrameCallback.
 *  - Media properties (duration/rate/muted/video size) are cached and only
 *    refreshed when their corresponding events fire.
 *  - State messages are throttled and de-duplicated, and all media event
 *    listeners are registered as passive.
 */
(() => {
  "use strict";

  const NATIVE_APP = "safariPlayer";
  const ACTIVE_CLASS = "__safari_player_active";
  const MIN_STATE_INTERVAL_MS = 200;
  const FALLBACK_POLL_MS = 250;

  const MEDIA_EVENTS = [
    "play",
    "playing",
    "pause",
    "ratechange",
    "volumechange",
    "durationchange",
    "loadedmetadata",
    "resize",
    "seeked",
    "ended",
  ];

  const LISTENER_OPTIONS = { capture: true, passive: true };

  let port = null;
  let active = false;
  let video = null;
  let fallbackTimer = null;
  let frameCallbackId = null;
  let controlObserver = null;
  let originalControls = null;
  let originalDisablePip = null;
  let lastStateJson = null;
  let lastSendAt = 0;

  // Cached media properties: only refreshed by their own events.
  let cachedPaused = true;
  let cachedDuration = 0;
  let cachedRate = 1;
  let cachedMuted = false;
  let cachedVideoWidth = 0;
  let cachedVideoHeight = 0;
  let lastKnownTime = 0;
  // Incremented for every scrub seek so stale "seeked" notifications are ignored and
  // the native preview only captures the frame of the latest target position.
  // Seek-preview scrub state: while scrubbing, playback is paused and seeks are coalesced to
  // the newest target, so each captured frame matches the position under the finger.
  let scrubActive = false;
  let scrubWasPaused = true;
  let scrubPendingTarget = null;
  let scrubSeekInFlight = false;
  let scrubRequestId = 0;
  let scrubIdleTimer = null;
  let scrubFrameCallbackId = null;
  let scrubFallbackTimer = null;

  function extensionApi() {
    if (typeof browser !== "undefined" && browser && browser.runtime) {
      return browser;
    }
    if (typeof chrome !== "undefined" && chrome && chrome.runtime) {
      return chrome;
    }
    return null;
  }

  function safeNumber(value, fallback) {
    return typeof value === "number" && isFinite(value) ? value : fallback;
  }

  function send(message) {
    if (!port) {
      return;
    }
    try {
      port.postMessage(message);
    } catch (e) {
      const deadPort = port;
      port = null;
      lastStateJson = null;
      try {
        deadPort.disconnect();
      } catch (err) {
        /* Ignore. */
      }
    }
  }

  function ensurePort() {
    if (port) {
      return true;
    }
    const api = extensionApi();
    if (!api) {
      return false;
    }
    try {
      const newPort = api.runtime.connectNative(NATIVE_APP);
      port = newPort;
      lastStateJson = null;
      newPort.onMessage.addListener(onNativeMessage);
      newPort.onDisconnect.addListener(() => {
        if (port === newPort) {
          port = null;
          lastStateJson = null;
        }
      });
      return true;
    } catch (e) {
      port = null;
      return false;
    }
  }

  function currentVideo() {
    const element = document.fullscreenElement || null;
    if (!element) {
      return null;
    }
    if (element.tagName === "VIDEO") {
      return element;
    }
    if (element.querySelector) {
      const inner = element.querySelector("video");
      if (inner) {
        return inner;
      }
    }
    return null;
  }

  function refreshCaches(readTime) {
    if (!video) {
      return;
    }
    cachedPaused = !!video.paused;
    cachedDuration = safeNumber(video.duration, 0);
    cachedRate = safeNumber(video.playbackRate, 1);
    cachedMuted = !!video.muted;
    cachedVideoWidth = safeNumber(video.videoWidth, 0);
    cachedVideoHeight = safeNumber(video.videoHeight, 0);
    if (readTime) {
      lastKnownTime = safeNumber(video.currentTime, 0);
    }
  }

  function buildState(type) {
    return {
      type,
      paused: cachedPaused,
      currentTime: lastKnownTime,
      duration: cachedDuration,
      playbackRate: cachedRate,
      muted: cachedMuted,
      videoWidth: cachedVideoWidth,
      videoHeight: cachedVideoHeight,
    };
  }

  function sendState(force) {
    if (!active) {
      return;
    }
    if (!port && !ensurePort()) {
      return;
    }
    const now = Date.now();
    if (!force && now - lastSendAt < MIN_STATE_INTERVAL_MS) {
      return;
    }
    const state = buildState("state");
    const json = JSON.stringify(state);
    if (!force && json === lastStateJson) {
      return;
    }
    lastStateJson = json;
    lastSendAt = now;
    send(state);
  }

  function startFrameLoop() {
    if (!video || frameCallbackId !== null) {
      return;
    }
    if (typeof video.requestVideoFrameCallback !== "function") {
      return;
    }
    const onFrame = (now, metadata) => {
      frameCallbackId = null;
      if (!active || !video) {
        return;
      }
      if (metadata && typeof metadata.mediaTime === "number") {
        lastKnownTime = metadata.mediaTime;
      }
      cachedPaused = false;
      sendState(false);
      if (!cachedPaused) {
        frameCallbackId = video.requestVideoFrameCallback(onFrame);
      }
    };
    frameCallbackId = video.requestVideoFrameCallback(onFrame);
  }

  function stopFrameLoop() {
    if (
      video &&
      frameCallbackId !== null &&
      typeof video.cancelVideoFrameCallback === "function"
    ) {
      try {
        video.cancelVideoFrameCallback(frameCallbackId);
      } catch (e) {
        /* Ignore. */
      }
    }
    frameCallbackId = null;
  }

  function startFallbackTimer() {
    if (fallbackTimer !== null) {
      return;
    }
    fallbackTimer = setInterval(() => {
      if (!active || !video || cachedPaused) {
        return;
      }
      lastKnownTime = safeNumber(video.currentTime, lastKnownTime);
      sendState(false);
    }, FALLBACK_POLL_MS);
  }

  function stopFallbackTimer() {
    if (fallbackTimer !== null) {
      clearInterval(fallbackTimer);
      fallbackTimer = null;
    }
  }

  function disableNativeControls() {
    if (!video) {
      return;
    }
    originalControls = !!video.controls;
    originalDisablePip =
      typeof video.disablePictureInPicture === "boolean"
        ? video.disablePictureInPicture
        : null;
    try {
      video.controls = false;
    } catch (e) {
      /* Ignore. */
    }
    // No Picture-in-Picture for the fullscreen player.
    if (originalDisablePip !== null) {
      try {
        video.disablePictureInPicture = true;
      } catch (e) {
        /* Ignore. */
      }
    }
    try {
      video.setAttribute("disablepictureinpicture", "");
    } catch (e) {
      /* Ignore. */
    }
    if (controlObserver) {
      controlObserver.disconnect();
    }
    controlObserver = new MutationObserver(() => {
      if (active && video && video.controls) {
        try {
          video.controls = false;
        } catch (e) {
          /* Ignore. */
        }
      }
    });
    controlObserver.observe(video, {
      attributes: true,
      attributeFilter: ["controls"],
    });
  }

  function restoreNativeControls() {
    if (controlObserver) {
      controlObserver.disconnect();
      controlObserver = null;
    }
    if (video) {
      try {
        video.controls = originalControls === null ? false : originalControls;
      } catch (e) {
        /* Ignore. */
      }
      try {
        video.removeAttribute("disablepictureinpicture");
      } catch (e) {
        /* Ignore. */
      }
      if (originalDisablePip !== null) {
        try {
          video.disablePictureInPicture = originalDisablePip;
        } catch (e) {
          /* Ignore. */
        }
      }
    }
    originalControls = null;
    originalDisablePip = null;
  }

  function onMediaEvent(event) {
    if (!video || !active) {
      return;
    }
    switch (event.type) {
      case "play":
      case "playing":
        cachedPaused = false;
        startFrameLoop();
        sendState(true);
        break;
      case "pause":
        cachedPaused = true;
        stopFrameLoop();
        sendState(true);
        break;
      case "ratechange":
        cachedRate = safeNumber(video.playbackRate, 1);
        sendState(true);
        break;
      case "volumechange":
        cachedMuted = !!video.muted;
        sendState(true);
        break;
      case "durationchange":
      case "loadedmetadata":
        cachedDuration = safeNumber(video.duration, 0);
        cachedVideoWidth = safeNumber(video.videoWidth, 0);
        cachedVideoHeight = safeNumber(video.videoHeight, 0);
        sendState(true);
        break;
      case "resize":
        cachedVideoWidth = safeNumber(video.videoWidth, 0);
        cachedVideoHeight = safeNumber(video.videoHeight, 0);
        sendState(true);
        break;
      case "seeked":
        lastKnownTime = safeNumber(video.currentTime, 0);
        sendState(true);
        break;
      case "ended":
        cachedPaused = true;
        stopFrameLoop();
        sendState(true);
        break;
      default:
        sendState(false);
        break;
    }
  }

  function attachMediaListeners() {
    if (!video) {
      return;
    }
    MEDIA_EVENTS.forEach((name) => {
      video.addEventListener(name, onMediaEvent, LISTENER_OPTIONS);
    });
  }

  function detachMediaListeners() {
    if (!video) {
      return;
    }
    MEDIA_EVENTS.forEach((name) => {
      video.removeEventListener(name, onMediaEvent, LISTENER_OPTIONS);
    });
  }

  function startPlayback(candidate) {
    video = candidate;
    active = true;
    lastStateJson = null;
    lastSendAt = 0;
    refreshCaches(true);
    ensurePort();
    send(buildState("activate"));
    disableNativeControls();
    const root = document.documentElement;
    if (root) {
      root.classList.add(ACTIVE_CLASS);
    }
    attachMediaListeners();
    if (typeof video.requestVideoFrameCallback === "function") {
      if (!cachedPaused) {
        startFrameLoop();
      }
    } else {
      startFallbackTimer();
    }
  }

  function stopPlayback() {
    endScrub(false);
    stopFrameLoop();
    stopFallbackTimer();
    detachMediaListeners();
    restoreNativeControls();
    const root = document.documentElement;
    if (root) {
      root.classList.remove(ACTIVE_CLASS);
    }
    if (active) {
      send({ type: "deactivate" });
    }
    active = false;
    video = null;
    lastStateJson = null;
    if (port) {
      const closedPort = port;
      port = null;
      try {
        closedPort.disconnect();
      } catch (e) {
        /* Ignore. */
      }
    }
  }

  function cancelScrubSeek() {
    if (scrubFrameCallbackId !== null && typeof video.cancelVideoFrameCallback === "function") {
      try {
        video.cancelVideoFrameCallback(scrubFrameCallbackId);
      } catch (e) {
        /* Ignore. */
      }
    }
    scrubFrameCallbackId = null;
    if (scrubFallbackTimer) {
      clearTimeout(scrubFallbackTimer);
      scrubFallbackTimer = null;
    }
    scrubSeekInFlight = false;
  }

  function sendScrubFrame(target) {
    if (!video || !active) {
      return;
    }
    send({ type: "scrubFrame", target: target });
  }

  function startNextScrubSeek() {
    if (!scrubActive || scrubSeekInFlight || scrubPendingTarget === null || !video) {
      return;
    }
    const target = scrubPendingTarget;
    scrubPendingTarget = null;
    const requestId = ++scrubRequestId;
    scrubSeekInFlight = true;
    // Register the frame callback BEFORE changing currentTime: Gecko schedules rVFC from
    // video frame invalidations, so a callback registered after the seek can miss the frame
    // (and while paused it would never fire, leaving the old frame visible).
    if (typeof video.requestVideoFrameCallback === "function") {
      try {
        scrubFrameCallbackId = video.requestVideoFrameCallback(function () {
          scrubFrameCallbackId = null;
          if (requestId !== scrubRequestId) {
            return;
          }
          if (scrubFallbackTimer) {
            clearTimeout(scrubFallbackTimer);
            scrubFallbackTimer = null;
          }
          scrubSeekInFlight = false;
          sendScrubFrame(target);
          startNextScrubSeek();
        });
      } catch (e) {
        scrubFrameCallbackId = null;
      }
    }
    try {
      video.currentTime = target;
    } catch (e) {
      /* Ignore. */
    }
    lastKnownTime = target;
    // Fallback for unseekable media / engines where rVFC does not fire while paused.
    scrubFallbackTimer = setTimeout(function () {
      if (requestId !== scrubRequestId) {
        return;
      }
      cancelScrubSeek();
      sendScrubFrame(target);
      startNextScrubSeek();
    }, 400);
  }

  function beginScrub() {
    if (scrubActive || !video) {
      return;
    }
    scrubActive = true;
    scrubWasPaused = !!video.paused;
    if (!video.paused) {
      try {
        video.pause();
      } catch (e) {
        /* Ignore. */
      }
    }
  }

  function endScrub(resume) {
    if (!scrubActive) {
      return;
    }
    scrubActive = false;
    scrubPendingTarget = null;
    if (scrubIdleTimer) {
      clearTimeout(scrubIdleTimer);
      scrubIdleTimer = null;
    }
    cancelScrubSeek();
    if (resume && !scrubWasPaused) {
      attemptPlay();
    }
  }

  function resetScrubIdleTimer() {
    if (scrubIdleTimer) {
      clearTimeout(scrubIdleTimer);
    }
    scrubIdleTimer = setTimeout(function () {
      endScrub(true);
    }, 1500);
  }

  function scrubTo(value) {
    if (!video) {
      return;
    }
    beginScrub();
    const duration = safeNumber(video.duration, 0);
    const target = Math.max(0, value);
    // Coalesce: only the newest target is kept. If a seek is in flight its frame is still
    // reported (it matches its own target); the pending one is started right after.
    scrubPendingTarget = duration > 0 ? Math.min(target, duration) : target;
    startNextScrubSeek();
    resetScrubIdleTimer();
  }

  function seekTo(value) {
    if (!video) {
      return;
    }
    const duration = safeNumber(video.duration, 0);
    const target = Math.max(0, value);
    video.currentTime = duration > 0 ? Math.min(target, duration) : target;
    lastKnownTime = video.currentTime;
  }

  function seekBy(delta) {
    if (!video) {
      return;
    }
    seekTo(safeNumber(video.currentTime, 0) + delta);
  }

  function attemptPlay() {
    if (!video) {
      return;
    }
    const attempt = video.play();
    if (attempt && attempt.catch) {
      attempt.catch(() => {
        if (!video) {
          return;
        }
        try {
          video.muted = true;
          const retry = video.play();
          if (retry && retry.catch) {
            retry.catch(() => {});
          }
        } catch (e) {
          /* Ignore. */
        }
      });
    }
  }

  function onNativeMessage(message) {
    if (!message || message.type !== "command" || !video || !active) {
      return;
    }
    const value = safeNumber(message.value, 0);
    try {
      switch (message.action) {
        case "play":
          attemptPlay();
          break;
        case "pause":
          video.pause();
          break;
        case "seekTo":
          seekTo(value);
          break;
        case "scrubTo":
          scrubTo(value);
          break;
        case "scrubEnd":
          endScrub(true);
          break;
        case "seekBy":
          seekBy(value);
          break;
        case "setRate":
          video.playbackRate = Math.min(Math.max(value, 0.25), 4);
          break;
        case "toggleMute":
          video.muted = !video.muted;
          break;
        case "exitFullscreen":
          if (document.exitFullscreen) {
            const result = document.exitFullscreen();
            if (result && result.catch) {
              result.catch(() => {});
            }
          }
          break;
        default:
          break;
      }
    } catch (e) {
      /* Ignore failing playback commands. */
    }
    refreshCaches(true);
    sendState(true);
  }

  function onFullscreenChange() {
    const candidate = currentVideo();
    if (candidate) {
      if (active && candidate === video) {
        sendState(true);
        return;
      }
      if (active) {
        stopPlayback();
      }
      startPlayback(candidate);
    } else if (active) {
      stopPlayback();
    }
  }

  document.addEventListener("fullscreenchange", onFullscreenChange, true);
  window.addEventListener("pageshow", onFullscreenChange);
  window.addEventListener(
    "pagehide",
    () => {
      if (active) {
        stopPlayback();
      }
    },
    true,
  );
})();
