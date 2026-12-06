/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/*
 * Iceraven Safari Player content script.
 *
 * Detects when a <video> element (or a container that wraps one) enters
 * DOM fullscreen, hides the page's own playback controls and reports real
 * time playback state to the native Safari-style player overlay through
 * GeckoView native messaging. It also receives playback commands from the
 * native side.
 */
(() => {
  "use strict";

  const NATIVE_APP = "safariPlayer";
  const ACTIVE_CLASS = "__safari_player_active";
  const STATE_INTERVAL_MS = 250;

  const MEDIA_EVENTS = [
    "timeupdate",
    "play",
    "playing",
    "pause",
    "ratechange",
    "volumechange",
    "durationchange",
    "seeking",
    "seeked",
    "loadedmetadata",
    "ended",
  ];

  let port = null;
  let active = false;
  let video = null;
  let stateTimer = null;
  let controlObserver = null;
  let originalControls = null;
  let lastStateJson = null;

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

  function buildState(type) {
    if (!video) {
      return { type };
    }
    return {
      type,
      paused: !!video.paused,
      currentTime: safeNumber(video.currentTime, 0),
      duration: safeNumber(video.duration, 0),
      playbackRate: safeNumber(video.playbackRate, 1),
      muted: !!video.muted,
      videoWidth: safeNumber(video.videoWidth, 0),
      videoHeight: safeNumber(video.videoHeight, 0),
    };
  }

  function sendState(force) {
    if (!active) {
      return;
    }
    if (!port && !ensurePort()) {
      return;
    }
    const state = buildState("state");
    const json = JSON.stringify(state);
    if (!force && json === lastStateJson) {
      return;
    }
    lastStateJson = json;
    send(state);
  }

  function disableNativeControls() {
    if (!video) {
      return;
    }
    originalControls = !!video.controls;
    try {
      video.controls = false;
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
    }
    originalControls = null;
  }

  function onMediaEvent() {
    sendState(false);
  }

  function attachMediaListeners() {
    if (!video) {
      return;
    }
    MEDIA_EVENTS.forEach((name) => {
      video.addEventListener(name, onMediaEvent, true);
    });
  }

  function detachMediaListeners() {
    if (!video) {
      return;
    }
    MEDIA_EVENTS.forEach((name) => {
      video.removeEventListener(name, onMediaEvent, true);
    });
  }

  function startPlayback(candidate) {
    video = candidate;
    active = true;
    lastStateJson = null;
    ensurePort();
    send(buildState("activate"));
    disableNativeControls();
    const root = document.documentElement;
    if (root) {
      root.classList.add(ACTIVE_CLASS);
    }
    attachMediaListeners();
    if (stateTimer) {
      clearInterval(stateTimer);
    }
    stateTimer = setInterval(() => sendState(false), STATE_INTERVAL_MS);
  }

  function stopPlayback() {
    if (stateTimer) {
      clearInterval(stateTimer);
      stateTimer = null;
    }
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

  function seekTo(value) {
    if (!video) {
      return;
    }
    const duration = safeNumber(video.duration, 0);
    const target = Math.max(0, value);
    video.currentTime = duration > 0 ? Math.min(target, duration) : target;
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
