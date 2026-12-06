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
  const STYLE_ID = "__safari_player_fullscreen_style";
  const STATE_INTERVAL_MS = 250;
  const MAX_CONNECT_RETRIES = 25;
  const CONNECT_RETRY_DELAY_MS = 120;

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
    "fullscreenchange",
  ];

  let port = null;
  let active = false;
  let video = null;
  let stateTimer = null;
  let controlObserver = null;
  let connectRetries = 0;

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
      port = null;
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
      port = api.runtime.connectNative(NATIVE_APP);
      port.onMessage.addListener(onNativeMessage);
      port.onDisconnect.addListener(() => {
        port = null;
      });
      return true;
    } catch (e) {
      port = null;
      return false;
    }
  }

  function retryConnect() {
    if (!active || port) {
      return;
    }
    if (ensurePort()) {
      connectRetries = 0;
      send(buildState("activate"));
      return;
    }
    if (connectRetries < MAX_CONNECT_RETRIES) {
      connectRetries += 1;
      setTimeout(retryConnect, CONNECT_RETRY_DELAY_MS);
    }
  }

  function currentVideo() {
    let element =
      document.fullscreenElement ||
      document.webkitFullscreenElement ||
      document.mozFullScreenElement ||
      null;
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

  function sendState() {
    if (!active) {
      return;
    }
    if (!port) {
      retryConnect();
    }
    send(buildState("state"));
  }

  function injectStyle() {
    if (document.getElementById(STYLE_ID)) {
      return;
    }
    const style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent = [
      /* Hide the browser / platform native media controls. */
      "video::-webkit-media-controls,",
      "video::-webkit-media-controls-enclosure,",
      "video::-webkit-media-controls-panel,",
      "video::-webkit-media-controls-overlay-play-button,",
      "video::-webkit-media-controls-start-playback-button",
      "{ display: none !important; opacity: 0 !important; }",
      /* Hide the most common site specific control overlays. */
      ".ytp-chrome-bottom, .ytp-chrome-top, .ytp-gradient-top, .ytp-gradient-bottom,",
      ".html5-video-controls, .vjs-control-bar, .jw-controls, .plyr__controls,",
      ".vp-controls, .dplayer-controller, .xgplayer-controls, .shaka-controls-container,",
      ".html5-video-player .ytp-chrome-bottom",
      "{ opacity: 0 !important; pointer-events: none !important; }",
    ].join(" ");
    const target = document.head || document.documentElement;
    if (target) {
      target.appendChild(style);
    }
  }

  function removeStyle() {
    const style = document.getElementById(STYLE_ID);
    if (style) {
      style.remove();
    }
  }

  function disableNativeControls() {
    if (!video) {
      return;
    }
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
        video.controls = true;
      } catch (e) {
        /* Ignore. */
      }
    }
  }

  function onMediaEvent() {
    sendState();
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
    connectRetries = 0;
    ensurePort();
    send(buildState("activate"));
    disableNativeControls();
    injectStyle();
    attachMediaListeners();
    if (stateTimer) {
      clearInterval(stateTimer);
    }
    stateTimer = setInterval(sendState, STATE_INTERVAL_MS);
  }

  function stopPlayback() {
    if (stateTimer) {
      clearInterval(stateTimer);
      stateTimer = null;
    }
    detachMediaListeners();
    restoreNativeControls();
    removeStyle();
    if (active) {
      send({ type: "deactivate" });
    }
    active = false;
    video = null;
    connectRetries = 0;
    if (port) {
      try {
        port.disconnect();
      } catch (e) {
        /* Ignore. */
      }
      port = null;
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

  function onNativeMessage(message) {
    if (!message || message.type !== "command" || !video || !active) {
      return;
    }
    const value = safeNumber(message.value, 0);
    try {
      switch (message.action) {
        case "play":
          {
            const result = video.play();
            if (result && result.catch) {
              result.catch(() => {});
            }
          }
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
    sendState();
  }

  function onFullscreenChange() {
    const candidate = currentVideo();
    if (candidate) {
      if (active && candidate === video) {
        sendState();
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
  document.addEventListener("webkitfullscreenchange", onFullscreenChange, true);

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
