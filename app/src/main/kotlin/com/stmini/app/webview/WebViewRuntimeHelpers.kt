package com.stmini.app.webview

/**
 * Runtime helpers injected into card iframes and the host shell:
 * - Mobile viewport adaptation (`--TH-viewport-height`, `--stmini-viewport-*`)
 * - Cleanup protector for timers, rAFs, DOM observers, and listeners on pagehide
 * - Iframe `console.*` / `window.onerror` / `unhandledrejection` capture & forwarding
 * - Dynamic `--SmartTheme*` CSS token update handler
 */
object WebViewRuntimeHelpers {
    const val VIEWPORT_META_TAG: String =
        """<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0, viewport-fit=cover">"""

    /**
     * Defines `installRuntimeHelpers(frameId, emitConsole)` and `applySmartThemeUpdate(theme)`
     * inside the card bootstrap scope.
     */
    fun buildCardHelpersScript(): String = """
        function applySmartThemeUpdate(theme) {
          if (!theme || typeof theme !== 'object') return;
          const rootStyle = document.documentElement && document.documentElement.style;
          if (!rootStyle) return;
          if (typeof theme.colorScheme === 'string' && theme.colorScheme) {
            rootStyle.setProperty('color-scheme', theme.colorScheme);
          }
          const vars = theme.cssVars;
          if (vars && typeof vars === 'object') {
            for (const [key, val] of Object.entries(vars)) {
              if (typeof key === 'string' && key.startsWith('--') && typeof val === 'string') {
                rootStyle.setProperty(key, val);
              }
            }
          }
        }

        function installRuntimeHelpers(frameId, emitConsole) {
          const safeEmit = typeof emitConsole === 'function' ? emitConsole : () => {};

          // 1. Iframe identity & Vue 3 compatibility flags (aligned with JS-Slash-Runner predefine.js)
          try {
            window.__TH_IFRAME_ID = frameId;
            if (!window.name) window.name = frameId;
            window.getIframeName = () => window.__TH_IFRAME_ID || frameId;
            window.__VUE_PROD_DEVTOOLS__ = true;
            window.__VUE_OPTIONS_API__ = true;
            window.__VUE_PROD_HYDRATION_MISMATCH_DETAILS__ = false;
          } catch (_) {}

          // 2. Mobile viewport adaptation (--TH-viewport-height)
          const updateViewport = (overrideHeight, overrideWidth) => {
            try {
              const rootStyle = document.documentElement && document.documentElement.style;
              if (!rootStyle) return;
              let parentHeight = 0;
              let parentWidth = 0;
              try {
                if (window.parent && window.parent !== window) {
                  parentHeight = Number(window.parent.innerHeight) || 0;
                  parentWidth = Number(window.parent.innerWidth) || 0;
                }
              } catch (_) {}
              const vvHeight = window.visualViewport ? Number(window.visualViewport.height) || 0 : 0;
              const vvWidth = window.visualViewport ? Number(window.visualViewport.width) || 0 : 0;
              const h = Number(overrideHeight) || parentHeight || vvHeight || Number(window.innerHeight) || 0;
              const w = Number(overrideWidth) || parentWidth || vvWidth || Number(window.innerWidth) || 0;
              if (h > 0 && Number.isFinite(h)) {
                const px = Math.round(h) + 'px';
                rootStyle.setProperty('--TH-viewport-height', px);
                rootStyle.setProperty('--stmini-viewport-height', px);
              }
              if (w > 0 && Number.isFinite(w)) {
                rootStyle.setProperty('--stmini-viewport-width', Math.round(w) + 'px');
              }
            } catch (_) {}
          };
          updateViewport();
          const onViewportResize = () => updateViewport();
          const onViewportMessage = event => {
            const d = event && event.data;
            if (d && (d.type === 'TH_UPDATE_VIEWPORT_HEIGHT' || d.type === 'stmini:viewport')) {
              updateViewport(d.height, d.width);
            }
          };
          window.addEventListener('resize', onViewportResize, {passive: true});
          window.addEventListener('orientationchange', onViewportResize, {passive: true});
          window.addEventListener('message', onViewportMessage);
          if (window.visualViewport && typeof window.visualViewport.addEventListener === 'function') {
            window.visualViewport.addEventListener('resize', onViewportResize);
          }

          // 3. Cleanup protector: safely tracks card timers, rAFs, observers & custom cleanups
          const MAX_TRACKED_HANDLES = 4096;
          const activeIntervals = new Set();
          const activeTimeouts = new Set();
          const activeRafs = new Set();
          const activeObservers = new Set();
          const customCleanups = new Set();
          let cleanedUp = false;

          const nativeSetInterval = window.setInterval ? window.setInterval.bind(window) : null;
          const nativeClearInterval = window.clearInterval ? window.clearInterval.bind(window) : null;
          const nativeSetTimeout = window.setTimeout ? window.setTimeout.bind(window) : null;
          const nativeClearTimeout = window.clearTimeout ? window.clearTimeout.bind(window) : null;
          const nativeRaf = typeof window.requestAnimationFrame === 'function' ? window.requestAnimationFrame.bind(window) : null;
          const nativeCancelRaf = typeof window.cancelAnimationFrame === 'function' ? window.cancelAnimationFrame.bind(window) : null;

          if (nativeSetInterval && nativeClearInterval) {
            window.setInterval = function(fn, delay, ...args) {
              if (cleanedUp) return 0;
              const id = nativeSetInterval(fn, delay, ...args);
              if (activeIntervals.size < MAX_TRACKED_HANDLES) activeIntervals.add(id);
              return id;
            };
            window.clearInterval = function(id) {
              activeIntervals.delete(id);
              return nativeClearInterval(id);
            };
          }

          if (nativeSetTimeout && nativeClearTimeout) {
            window.setTimeout = function(fn, delay, ...args) {
              if (cleanedUp) return 0;
              let id;
              const wrapped = typeof fn === 'function'
                ? (...cbArgs) => { activeTimeouts.delete(id); return fn(...cbArgs); }
                : fn;
              id = nativeSetTimeout(wrapped, delay, ...args);
              if (activeTimeouts.size < MAX_TRACKED_HANDLES) activeTimeouts.add(id);
              return id;
            };
            window.clearTimeout = function(id) {
              activeTimeouts.delete(id);
              return nativeClearTimeout(id);
            };
          }

          if (nativeRaf && nativeCancelRaf) {
            window.requestAnimationFrame = function(fn) {
              if (cleanedUp) return 0;
              let id;
              id = nativeRaf(ts => {
                activeRafs.delete(id);
                if (typeof fn === 'function') return fn(ts);
              });
              if (activeRafs.size < MAX_TRACKED_HANDLES) activeRafs.add(id);
              return id;
            };
            window.cancelAnimationFrame = function(id) {
              activeRafs.delete(id);
              return nativeCancelRaf(id);
            };
          }

          const wrapObserver = name => {
            const NativeObs = window[name];
            if (typeof NativeObs !== 'function') return;
            try {
              const Wrapped = function(...args) {
                const instance = new NativeObs(...args);
                if (!cleanedUp && activeObservers.size < MAX_TRACKED_HANDLES) {
                  activeObservers.add(instance);
                  const origDisconnect = instance.disconnect.bind(instance);
                  instance.disconnect = function() {
                    activeObservers.delete(instance);
                    return origDisconnect();
                  };
                }
                return instance;
              };
              Wrapped.prototype = NativeObs.prototype;
              window[name] = Wrapped;
            } catch (_) {}
          };
          wrapObserver('MutationObserver');
          wrapObserver('ResizeObserver');
          wrapObserver('IntersectionObserver');

          const runCleanup = () => {
            if (cleanedUp) return;
            cleanedUp = true;
            window.removeEventListener('resize', onViewportResize);
            window.removeEventListener('orientationchange', onViewportResize);
            window.removeEventListener('message', onViewportMessage);
            if (window.visualViewport && typeof window.visualViewport.removeEventListener === 'function') {
              try { window.visualViewport.removeEventListener('resize', onViewportResize); } catch (_) {}
            }
            if (nativeClearInterval) {
              for (const id of activeIntervals) { try { nativeClearInterval(id); } catch (_) {} }
            }
            activeIntervals.clear();
            if (nativeClearTimeout) {
              for (const id of activeTimeouts) { try { nativeClearTimeout(id); } catch (_) {} }
            }
            activeTimeouts.clear();
            if (nativeCancelRaf) {
              for (const id of activeRafs) { try { nativeCancelRaf(id); } catch (_) {} }
            }
            activeRafs.clear();
            for (const obs of activeObservers) {
              try { obs.disconnect(); } catch (_) {}
            }
            activeObservers.clear();
            for (const fn of customCleanups) {
              try { fn(); } catch (_) {}
            }
            customCleanups.clear();
            try { if (typeof window.eventClearAll === 'function') window.eventClearAll(); } catch (_) {}
          };

          window.__STMINI_CLEANUP__ = {
            register(fn) {
              if (typeof fn === 'function' && !cleanedUp) customCleanups.add(fn);
              return () => customCleanups.delete(fn);
            },
            run: runCleanup,
            stats() {
              return {
                intervals: activeIntervals.size,
                timeouts: activeTimeouts.size,
                rafs: activeRafs.size,
                observers: activeObservers.size,
                callbacks: customCleanups.size,
                cleaned: cleanedUp,
              };
            },
          };
          window.addEventListener('pagehide', runCleanup, {once: true});

          // 4. Console & uncaught error capture (preserves original console output)
          const MAX_LOG_CHARS = 4096;
          const isErrorLike = v => v instanceof Error ||
            (v != null && typeof v === 'object' && (
              Object.prototype.toString.call(v) === '[object Error]' ||
              (typeof v.message === 'string' && typeof v.stack === 'string')
            ));
          const formatArg = arg => {
            if (typeof arg === 'string') return arg;
            if (arg === null) return 'null';
            if (arg === undefined) return 'undefined';
            if (typeof arg === 'number' || typeof arg === 'boolean' || typeof arg === 'bigint') return String(arg);
            if (typeof arg === 'symbol') return arg.toString();
            if (typeof arg === 'function') return '[Function' + (arg.name ? ': ' + arg.name : '') + ']';
            if (isErrorLike(arg)) return arg.stack || ((arg.name || 'Error') + ': ' + arg.message);
            if (typeof Element !== 'undefined' && arg instanceof Element) {
              return '<' + arg.tagName.toLowerCase() + (arg.id ? '#' + arg.id : '') + '>';
            }
            try {
              const seen = new WeakSet();
              return JSON.stringify(arg, (key, value) => {
                if (typeof value === 'bigint') return value.toString() + 'n';
                if (isErrorLike(value)) return value.stack || ((value.name || 'Error') + ': ' + value.message);
                if (value && typeof value === 'object') {
                  if (seen.has(value)) return '[Circular]';
                  seen.add(value);
                }
                return value;
              });
            } catch (_) {
              try { return String(arg); } catch (__) { return '[Unserializable]'; }
            }
          };

          const formatMessage = args => {
            const joined = Array.from(args, formatArg).join(' ');
            return joined.length <= MAX_LOG_CHARS ? joined : joined.slice(0, MAX_LOG_CHARS - 1) + '…';
          };

          let inForward = false;
          const forward = (level, message, source, line, column) => {
            if (inForward) return;
            inForward = true;
            try {
              safeEmit({
                level,
                message: typeof message === 'string' && message.length > MAX_LOG_CHARS
                  ? message.slice(0, MAX_LOG_CHARS - 1) + '…'
                  : String(message ?? ''),
                source: source ? String(source) : null,
                line: typeof line === 'number' && Number.isFinite(line) ? line : null,
                column: typeof column === 'number' && Number.isFinite(column) ? column : null,
                timestamp: Date.now(),
              });
            } catch (_) {
              // Never fail card execution because of log forwarding.
            } finally {
              inForward = false;
            }
          };

          const origConsole = {};
          for (const level of ['log', 'debug', 'info', 'warn', 'error']) {
            const original = typeof console[level] === 'function' ? console[level].bind(console) : () => {};
            origConsole[level] = original;
            try {
              console[level] = function(...args) {
                forward(level, formatMessage(args), null, null, null);
                return original(...args);
              };
            } catch (_) {}
          }

          window.addEventListener('error', event => {
            if (!event) return;
            const err = event.error;
            const msg = err ? formatArg(err) : (event.message || 'Uncaught error');
            forward('error', msg, event.filename || null, event.lineno ?? null, event.colno ?? null);
          });

          window.addEventListener('unhandledrejection', event => {
            const reason = event ? event.reason : undefined;
            const msg = 'Unhandled promise rejection: ' + formatArg(reason);
            forward('error', msg, null, null, null);
          });

          return {updateViewport, runCleanup, origConsole};
        }
    """.trimIndent()

    /**
     * Snippet for the trusted host shell to notify live card iframes whenever viewport dimensions change.
     */
    fun buildHostViewportScript(): String = """
        let viewportTimer = null;
        const broadcastViewport = () => {
          const payload = {type:'TH_UPDATE_VIEWPORT_HEIGHT', height:window.innerHeight, width:window.innerWidth};
          for (const [frameId, entry] of frames) {
            if (live(frameId, entry)) {
              try { entry.contentWindow.postMessage(payload, HOST_ORIGIN); } catch (_) {}
            }
          }
        };
        const scheduleViewportBroadcast = () => {
          if (viewportTimer !== null) return;
          viewportTimer = setTimeout(() => { viewportTimer = null; broadcastViewport(); }, 50);
        };
        window.addEventListener('resize', scheduleViewportBroadcast, {passive:true});
        window.addEventListener('orientationchange', scheduleViewportBroadcast, {passive:true});
    """.trimIndent()
}
