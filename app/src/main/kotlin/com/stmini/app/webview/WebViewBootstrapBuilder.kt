package com.stmini.app.webview

import kotlinx.serialization.json.JsonPrimitive

/** Two separate programs. Card code never runs in the trusted shell. */
private val STREAM_SCRIPT_TAG_REGEX = Regex("""(?i)<\s*/?\s*script\b""")
private val STREAM_DOCUMENT_TAG_REGEX = Regex("""(?i)<\s*(?:!doctype|/?\s*(?:html|head|body))\b""")

/** FNV-1a 64-bit content hash used for streaming HTML de-duplication. */
internal fun stableHtmlHash64(value: String): Long {
    var hash = -3750763034362895579L
    for (ch in value) {
        hash = hash xor ch.code.toLong()
        hash *= 1099511628211L
    }
    return hash
}

/**
 * Throttles streamed card DOM updates (default 300ms) and skips duplicate HTML payloads.
 * Keeps the newest accepted content; rejected updates are retried when the caller sends again.
 */
internal class StreamingHtmlUpdateGate(
    initialHash: Long? = null,
    val minIntervalMs: Long = 300L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var lastAcceptedHash: Long? = initialHash
    private var lastAcceptedAtMs: Long = Long.MIN_VALUE / 4
    private var acceptedCount: Int = 0

    fun shouldApply(html: String, force: Boolean = false): Boolean {
        val hash = stableHtmlHash64(html)
        if (!force && hash == lastAcceptedHash) return false
        val now = nowMs()
        if (!force && acceptedCount > 0 && now - lastAcceptedAtMs < minIntervalMs) return false
        lastAcceptedHash = hash
        lastAcceptedAtMs = now
        acceptedCount++
        return true
    }

    fun reset(initialHash: Long? = null) {
        lastAcceptedHash = initialHash
        lastAcceptedAtMs = Long.MIN_VALUE / 4
        acceptedCount = 0
    }
}

object WebViewBootstrapBuilder {
    /** Pure HTML/CSS fragments (no script/document shell) can be updated in place via innerHTML. */
    fun isPureStreamingFragment(html: String): Boolean {
        val trimmed = html.trim()
        if (trimmed.isEmpty() || !trimmed.contains('<') || !trimmed.contains('>')) return false
        if (STREAM_SCRIPT_TAG_REGEX.containsMatchIn(trimmed)) return false
        if (STREAM_DOCUMENT_TAG_REGEX.containsMatchIn(trimmed)) return false
        return true
    }

    fun build(): String = """
        (() => {
          'use strict';
          const HOST_ORIGIN = '$HOST_ORIGIN';
          const root = document.getElementById('stmini-root');
          const frames = new Map();
          const hosts = createClient(message => sendNative({kind:'host-request', sourceOrigin:observedHostOrigin, request:message}));
          let nativePort = null;
          let observedHostOrigin = null;
          const sendNative = message => {
            if (!nativePort || !observedHostOrigin) throw new Error('Native bridge is unavailable');
            nativePort.postMessage(JSON.stringify(message));
          };
          const nativeReady = () => {
            if (nativePort && observedHostOrigin) sendNative({kind:'ready', sourceOrigin:observedHostOrigin});
          };
          const closeFrame = frameId => {
            const entry = frames.get(frameId);
            if (!entry) return;
            frames.delete(frameId);
            if (entry.channel) entry.channel.close();
            entry.frame.remove();
          };
          const live = (frameId, entry) => frames.get(frameId) === entry && entry.frame.isConnected &&
            entry.frame.contentWindow === entry.contentWindow;
          const drop = (frameId, entry) => {
            if (frames.get(frameId) !== entry) return;
            closeFrame(frameId);
            sendNative({kind:'drop', frameId, documentId:entry.documentId});
          };
          const activate = (frameId, entry) => {
            if (!live(frameId, entry) || !entry.loaded || entry.channel) return;
            const channel = new MessageChannel();
            entry.channel = channel.port1;
            channel.port1.onmessageerror = () => drop(frameId, entry);
            channel.port1.onmessage = event => {
              if (!live(frameId, entry)) return;
              const message = event.data;
              if (!entry.binding) return;
              try {
                if (message?.kind !== 'request' && message?.kind !== 'stmini:height' && message?.kind !== 'stmini:console') throw new TypeError('Invalid card message');
                if (message?.kind === 'stmini:height') {
                  const h = Math.max(80, Number(message.request?.height) || 80);
                  entry.frame.style.height = h + 'px';
                }
                sendNative({kind:message.kind, frameId, documentId:entry.documentId,
                  auth:{...entry.binding, sourceOrigin:entry.sourceOrigin}, request:message.request});
              } catch (error) {
                console.error('Card message could not be forwarded', error);
                const id = message?.request?.requestId;
                entry.channel.postMessage({requestId:typeof id === 'string' && id.length <= 128 ? id : '',
                  status:'PROTOCOL_ERROR', payload:null, approvalRequestId:null,
                  error:{code:'protocol_error', message:'Invalid card transport envelope'}});
              }
            };
            entry.contentWindow.postMessage({type:'stmini:init', frameId}, HOST_ORIGIN, [channel.port2]);
            sendNative({kind:'activate', frameId, documentId:entry.documentId, sourceOrigin:HOST_ORIGIN});
          };
          const createFrame = (frameId, html, options) => {
            const url = new URL(html.url);
            if (url.origin !== '$HOST_ORIGIN' || url.pathname !== '/card/' + options.documentId || url.search || url.hash) {
              throw new Error('Invalid card document');
            }
            const previous = frames.get(frameId);
            if (previous) closeFrame(frameId);
            placeholders.get(frameId)?.remove();
            placeholders.delete(frameId);
            const frame = document.createElement('iframe');
            frame.referrerPolicy = 'no-referrer';
            frame.style.cssText = 'display:block;width:100%;height:80px;border:0';
            const entry = {frame, documentId:options.documentId, initContext:options.initContext || {}, sourceOrigin:HOST_ORIGIN, eventIds:new Set(), eventOrder:[]};
            frame.addEventListener('load', () => {
              if (!live(frameId, entry) || entry.loaded) return;
              entry.loaded = true;
              activate(frameId, entry);
              try { entry.contentWindow.postMessage({type:'TH_UPDATE_VIEWPORT_HEIGHT', height:window.innerHeight, width:window.innerWidth}, HOST_ORIGIN); } catch (_) {}
            });
            frame.src = url.href;
            root.appendChild(frame);
            entry.contentWindow = frame.contentWindow;
            if (!entry.contentWindow) { frame.remove(); throw new Error('Frame is unavailable'); }
            frames.set(frameId, entry);

          };
          const placeholders = new Map();
          new MutationObserver(() => {
            for (const [frameId, entry] of frames) {
              if (!live(frameId, entry)) drop(frameId, entry);
            }
          }).observe(root, {childList:true, subtree:true});
          const attachNativePort = port => {
            nativePort = port;
            port.onmessageerror = () => console.error('Invalid native bridge message');
            port.onmessage = event => {
              let message;
              try { message = JSON.parse(event.data); }
              catch (error) { console.error('Invalid native bridge JSON', error); return; }
              const frameId = message.frameId;
              const entry = frames.get(frameId);
              switch (message.kind) {
                case 'mount':
                  try { createFrame(frameId, message.html, message.options); }
                  catch (error) {
                    console.error('Card registration failed', error);
                    sendNative({kind:'mount-error', frameId, documentId:message.options.documentId, message:error?.message || 'Card registration failed'});
                  }
                  break;
                case 'remove':
                  closeFrame(frameId);
                  placeholders.get(frameId)?.remove();
                  placeholders.delete(frameId);
                  if (message.summary !== null && message.summary !== undefined) {
                    const summary = document.createElement('div');
                    summary.textContent = message.summary;
                    placeholders.set(frameId, summary);
                    root.prepend(summary);
                  }
                  break;
                case 'binding':
                  if (!entry || !live(frameId, entry) || !entry.channel || entry.binding || entry.documentId !== message.documentId) break;
                      entry.binding = message.auth;
                  entry.channel.postMessage({kind:'binding', auth:entry.binding});
                  entry.channel.postMessage({kind:'init', context:entry.initContext});
                  break;
                case 'height':
                  if (entry && live(frameId, entry) && entry.documentId === message.documentId) {
                    entry.frame.style.height = Math.max(80, Number(message.height) || 80) + 'px';
                  }
                  break;
                case 'event':
                  if (entry && live(frameId, entry) && entry.documentId === message.documentId) {
                    const eventId = typeof message.eventId === 'string' ? message.eventId : '';
                    if (eventId && entry.eventIds.has(eventId)) break;
                    if (eventId) {
                      entry.eventIds.add(eventId); entry.eventOrder.push(eventId);
                      if (entry.eventOrder.length > 128) entry.eventIds.delete(entry.eventOrder.shift());
                    }
                    entry.channel.postMessage({kind:'event', eventId, sequence:message.sequence, name:message.name, payload:message.payload});
                  }
                  break;
                case 'theme':
                  for (const [liveFrameId, liveEntry] of frames) {
                    if (live(liveFrameId, liveEntry) && liveEntry.channel) {
                      liveEntry.channel.postMessage({kind:'theme', theme:message.theme});
                    }
                  }
                  break;
                case 'stream-html':
                case 'stmini:stream-html':
                  if (entry && live(frameId, entry) && entry.documentId === message.documentId && entry.channel) {
                    entry.channel.postMessage({kind:'stmini:stream-html', html:message.html});
                  }
                  break;
                case 'response':
                  if (message.documentId == null) hosts.receive(message.response);
                  else if (entry && live(frameId, entry) && entry.documentId === message.documentId) entry.channel.postMessage(message.response);
                  break;
              }
            };
            nativeReady();
          };
          window.addEventListener('message', event => {
            if (event.data === 'stmini-native' && !nativePort && event.source === null &&
                (event.origin === '' || event.origin === HOST_ORIGIN) && event.ports.length === 1) {
              attachNativePort(event.ports[0]);
              return;
            }
            if (event.data === 'stmini:host-origin' && event.source === window && event.origin === HOST_ORIGIN && !observedHostOrigin) {
              observedHostOrigin = event.origin;
              nativeReady();
              return;
            }
            });
          window.postMessage('stmini:host-origin', HOST_ORIGIN);
          ${WebViewRuntimeHelpers.buildHostViewportScript()}
          installApi(hosts);
          $clientApi
        })();
    """.trimIndent()

    internal fun cardHtml(
        frameId: String,
        documentId: String,
        html: String,
        scripts: List<String> = emptyList(),
        initContext: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
        themeTokens: SmartThemeCssTokens = SmartThemeCssTokens.Default,
    ): String = """
        <!doctype html><meta charset="utf-8">${WebViewRuntimeHelpers.VIEWPORT_META_TAG}
        ${themeTokens.toStyleTag()}
        <script>
        (() => {
          'use strict';
          document.currentScript.remove();
          const HOST_ORIGIN = '$HOST_ORIGIN';
          const frameId = ${scriptString(frameId)};
          const documentId = ${scriptString(documentId)};
          window.__STMINI_INIT__ = JSON.parse(${scriptString(initContext.toString())});
          let port = null;
          let binding = null;
          let sequence = 0;
          let contentRevision = 0;
          let heightTimer;
          let heightDirty = false;
          let settleTimer;
          const queuedRequests = [];
          const queuedLogs = [];
          const MAX_QUEUED_LOGS = 64;
          // Capture the DOM methods before card code runs. The public API never exposes the port.
          const call = Function.prototype.call.bind(Function.prototype.call);
          const listen = EventTarget.prototype.addEventListener;
          const stopPropagation = Event.prototype.stopImmediatePropagation;
          const postPort = MessagePort.prototype.postMessage;
          const startPort = MessagePort.prototype.start;
          const closePort = MessagePort.prototype.close;
          const readEvent = name => Object.getOwnPropertyDescriptor(MessageEvent.prototype, name).get;
          const eventSource = readEvent('source');
          const eventOrigin = readEvent('origin');
          const eventData = readEvent('data');
          const eventPorts = readEvent('ports');
          const parentWindow = window.parent;
          const nativeSetTimeout = window.setTimeout.bind(window);
          const nativeClearTimeout = window.clearTimeout.bind(window);
          const nativeReplaceChild = Node.prototype.replaceChild;
          Node.prototype.replaceChild = function(next, previous) {
            if (next && previous && next.tagName === 'SCRIPT' && previous.tagName === 'SCRIPT' &&
                next.type === 'module' && !next.textContent && previous.src) next.src = previous.src;
            return nativeReplaceChild.call(this, next, previous);
          };
          const emitConsole = entry => {
            if (!binding || !port) {
              if (queuedLogs.length >= MAX_QUEUED_LOGS) queuedLogs.shift();
              queuedLogs.push(entry);
              return;
            }
            try { call(postPort, port, {kind:'stmini:console', request:entry}); } catch (_) {}
          };
          const client = createClient(request => {
            if (!binding) { if (queuedRequests.length < 64) queuedRequests.push(request); else throw new Error('Bridge queue is full'); return; }
            call(postPort, port, {kind:'request', request});
          }, event => window.dispatchEvent(new CustomEvent('xiaobai:event', {detail:event})));
          const emitHeight = () => {
            if (!binding) return;
            const body = document.body;
            const docEl = document.documentElement;
            const bodyRectH = body ? body.getBoundingClientRect().height : 0;
            const docRectH = docEl ? docEl.getBoundingClientRect().height : 0;
            const measured = Math.max(
              body ? body.scrollHeight : 0,
              docEl ? docEl.scrollHeight : 0,
              body ? body.offsetHeight : 0,
              bodyRectH,
              docRectH
            );
            const height = Math.ceil(measured) + 16;
            call(postPort, port, {kind:'stmini:height', request:{height, sequence:++sequence, contentRevision}});
          };
          const scheduleSettle = () => {
            if (settleTimer !== undefined) nativeClearTimeout(settleTimer);
            settleTimer = nativeSetTimeout(() => {
              settleTimer = undefined;
              emitHeight();
            }, 140);
          };
          const report = () => {
            if (!binding) return;
            if (heightTimer !== undefined) {
              heightDirty = true;
              return;
            }
            heightDirty = false;
            heightTimer = nativeSetTimeout(() => {
              heightTimer = undefined;
              emitHeight();
              if (heightDirty) {
                heightDirty = false;
                report();
              } else {
                scheduleSettle();
              }
            }, 65);
          };
          const MAX_STREAM_HTML_CHARS = 4 * 1024 * 1024;
          const applyStreamHtml = html => {
            if (typeof html !== 'string' || html.length > MAX_STREAM_HTML_CHARS || !document.body) return false;
            const lower = html.toLowerCase();
            if (lower.includes('<script') || lower.includes('</script')) return false;
            // In-place fragment replacement reuses this iframe and the injected --SmartTheme* stylesheet.
            document.body.innerHTML = html;
            ++contentRevision;
            report();
            return true;
          };
          window.__STMINI_STREAM_UPDATE__ = applyStreamHtml;
          function acceptInit(event) {
            if (call(eventSource, event) !== parentWindow || call(eventOrigin, event) !== HOST_ORIGIN || !event.isTrusted) return;
            const data = call(eventData, event);
            const ports = call(eventPorts, event);
            if (data?.type !== 'stmini:init' || data.frameId !== frameId || ports.length !== 1) return;
            call(stopPropagation, event);
            if (port) { call(closePort, ports[0]); return; }
            port = ports[0];
            call(listen, port, 'messageerror', () => console.error('Invalid card bridge message'));
            call(listen, port, 'message', event => {
              const message = call(eventData, event);
              if (!binding && message?.kind === 'binding' && message.auth?.frameId === frameId) {
                binding = message.auth;
                report();
                while (queuedLogs.length) {
                  try { call(postPort, port, {kind:'stmini:console', request:queuedLogs.shift()}); } catch (_) { break; }
                }
                while (queuedRequests.length) call(postPort, port, {kind:'request', request:queuedRequests.shift()});
                window.dispatchEvent(new Event('stmini:ready'));
              } else if (message?.kind === 'init') {
                window.__STMINI_INIT__ = message.context || {};
                window.dispatchEvent(new CustomEvent('stmini:init', {detail:window.__STMINI_INIT__}));
              } else if (message?.kind === 'theme') {
                applySmartThemeUpdate(message.theme);
                window.dispatchEvent(new CustomEvent('stmini:theme', {detail:message.theme}));
              } else if (message?.kind === 'stmini:stream-html' || message?.kind === 'stream-html') {
                if (binding) applyStreamHtml(message.html);
              } else if (binding) client.receive(message);
            });
            call(startPort, port);
          }
          window.addEventListener('message', acceptInit, true);
          ${WebViewThirdPartyPreloads.buildAllPreloadsScript()}
          installApi(client);
          const mo = new MutationObserver(() => { ++contentRevision; report(); });
          mo.observe(document.documentElement, {subtree:true, childList:true, attributes:true, characterData:true});
          const ro = new ResizeObserver(report);
          ro.observe(document.documentElement);
          window.addEventListener('DOMContentLoaded', () => { if (document.body) ro.observe(document.body); report(); });
          if (document.fonts && document.fonts.ready) { document.fonts.ready.then(report).catch(() => {}); }
          window.addEventListener('load', () => { if (document.body) ro.observe(document.body); report(); });
          window.addEventListener('pagehide', () => {
            if (heightTimer !== undefined) nativeClearTimeout(heightTimer);
            if (settleTimer !== undefined) nativeClearTimeout(settleTimer);
            try { mo.disconnect(); } catch (_) {}
            try { ro.disconnect(); } catch (_) {}
            if (port) call(closePort, port);
          }, {once:true});
          ${WebViewRuntimeHelpers.buildCardHelpersScript()}
          installRuntimeHelpers(frameId, emitConsole);
          window.parent.postMessage({type:'stmini:ready', frameId, documentId}, HOST_ORIGIN);
          $clientApi
        })();
        </script>
        <script src="https://cdn.jsdelivr.net/npm/vue@3.5.13/dist/vue.global.prod.js"></script>
        $html
        ${scripts.filter(String::isNotBlank).joinToString("\n") { script ->
            val type = if (script.trimStart().startsWith("import ") || script.contains("\nimport ")) " type=\"module\"" else ""
            "<script$type>\n$script\n</script>"
        }}
    """.trimIndent()

    private fun scriptString(value: String) = JsonPrimitive(value).toString().replace("<", "\\u003c")

    private const val clientApi = """
          function createClient(send, onEvent = () => {}) {
            let sequence = 0;
            const pending = new Map();
            return {
              request(method, params = {}, baseRevision = 0) {
                return new Promise((resolve, reject) => {
                  if (pending.size >= 64) return reject(new Error('Bridge queue is full'));
                  const requestId = 'web-' + (++sequence);
                  pending.set(requestId, {resolve, reject});
                  try { send({requestId, method, params, baseRevision}); }
                  catch (error) { pending.delete(requestId); reject(error); }
                });
              },
              receive(response) {
                if (response?.kind === 'event') { onEvent(response); return; }
                const item = pending.get(response?.requestId);
                if (!item) { if (response?.status !== 'OK') console.error('Bridge response', response); return; }
                pending.delete(response.requestId);
                if (response.status === 'OK') item.resolve(response.payload);
                else item.reject(Object.assign(new Error(response.error?.message ?? response.status), {
                  code:response.error?.code ?? response.status, response
                }));
              }
            };
          }
          function installApi(client) {
            const request = client.request.bind(client);
            const local = new Map();
            let lastCommit = Promise.resolve();
            const overlay = {
              read(key) { return local.get(key)?.value; },
              write(key, value, method='tavern.variables.update', params={}) {
                const before = local.get(key);
                const optimistic = {value, revision:before?.revision ?? 0, failed:false, before};
                local.set(key, optimistic);
                const commit = lastCommit.then(() => {
                  const baseRevision = local.get(key)?.revision ?? 0;
                  return request(method, params, baseRevision);
                }).then(result => {
                  if (result?.conflict || result?.expiredEpoch || typeof result?.revision !== 'number') {
                    throw Object.assign(new Error(result?.expiredEpoch ? 'Scope epoch expired' : 'Write was not committed'), {code:result?.expiredEpoch ? 'EXPIRED_EPOCH' : 'CONFLICT', response:result});
                  }
                  optimistic.revision = result.revision;
                  optimistic.failed = false;
                  optimistic.before = null;
                  return result;
                }).catch(error => {
                  optimistic.failed = true;
                  if (local.get(key) === optimistic) {
                    let rollback = before;
                    while (rollback?.failed) rollback = rollback.before;
                    if (rollback) local.set(key, rollback); else local.delete(key);
                  }
                  throw error;
                });
                lastCommit = commit.then(() => undefined, () => undefined);
                return commit;
              },
              readWriteRead(key, value, method, params) {
                const committed = this.write(key, value, method, params);
                return {value:this.read(key), committed};
              }
            };
            const normalizeVarScope = (option) => {
              const o = option && typeof option === 'object' ? option : {};
              const type = o.type || o.scope || 'chat';
              const out = {type, scope:type};
              if (o.id !== undefined) out.id = o.id;
              if (o.chat_id !== undefined) out.chat_id = o.chat_id;
              if (o.message_id !== undefined) out.message_id = o.message_id;
              if (o.swipe_id !== undefined) out.swipe_id = o.swipe_id;
              return out;
            };
            const scopeRevs = new Map();
            const varRevKey = s => [s.type, s.id ?? '', s.chat_id ?? '', s.message_id ?? '', s.swipe_id ?? ''].join(':');
            const withScopeRev = (scope, fn) => {
              const k = varRevKey(scope);
              const cached = scopeRevs.get(k);
              const runWith = rev => fn(rev).then(res => {
                if (typeof res?.revision === 'number') scopeRevs.set(k, res.revision);
                return res;
              });
              const fetchAndRun = () => request('tavern.variables.get', scope).then(snap => {
                const rev = typeof snap?.revision === 'number' ? snap.revision : 0;
                scopeRevs.set(k, rev);
                return runWith(rev);
              });
              if (typeof cached !== 'number') return fetchAndRun();
              return runWith(cached).catch(err => {
                if (err?.code === 'conflict' || err?.code === 'CONFLICT') return fetchAndRun();
                throw err;
              });
            };
            const scopeValues = new Map();
            const clone = value => value == null ? value : JSON.parse(JSON.stringify(value));
            const scopeKey = scope => varRevKey(scope);
            const initialScope = scope => {
              const scopes = window.__STMINI_INIT__?.variables?.scopes || {};
              return scopes[scopeKey(scope)] || scopes[scope.type] || {};
            };
            const getVariables = option => {
              const scope = normalizeVarScope(option);
              if (scope.type === 'message' && Number(scope.message_id) < 0) {
                const count = Number(window.__STMINI_INIT__?.messages?.length || 0);
                scope.message_id = Math.max(0, count + Number(scope.message_id));
              }
              const key = scopeKey(scope);
              if (!scopeValues.has(key)) scopeValues.set(key, clone(initialScope(scope)) || {});
              request('tavern.variables.get', scope).then(res => {
                if (res && typeof res === 'object') {
                  if (typeof res.revision === 'number') scopeRevs.set(key, res.revision);
                  if ('variables' in res) scopeValues.set(key, clone(res.variables) || {});
                }
              }).catch(() => {});
              return clone(scopeValues.get(key));
            };
            const replaceVariables = (vars, option) => {
              const scope = normalizeVarScope(option);
              const payload = vars && typeof vars === 'object' ? clone(vars) : {};
              scopeValues.set(scopeKey(scope), payload);
              return withScopeRev(scope, rev => request('tavern.variables.replace', {...scope, variables:payload}, rev));
            };
            const insertOrAssignVariables = (vars, option) => {
              const scope = normalizeVarScope(option);
              const payload = vars && typeof vars === 'object' ? clone(vars) : {};
              const current = getVariables(scope) || {};
              const merged = Object.assign({}, current, payload);
              scopeValues.set(scopeKey(scope), merged);
              return withScopeRev(scope, rev => request('tavern.variables.insertOrAssign', {...scope, variables:payload}, rev));
            };
            const updateVariablesWith = (updater, option) => {
              const scope = normalizeVarScope(option);
              const current = clone(getVariables(scope) || {});
              const next = typeof updater === 'function' ? updater(current) : updater;
              const payload = next && typeof next === 'object' ? clone(next) : current;
              scopeValues.set(scopeKey(scope), payload);
              return withScopeRev(scope, rev => request('tavern.variables.replace', {...scope, variables:payload}, rev));
            };
            const triggerSlash = script => {
              const raw = String(script ?? '').trim();
              const normalized = !raw ? '' : (raw.startsWith('/') ? raw : '/' + raw);
              return request('tavern.triggerSlash', {script:normalized});
            };
            const getCurrentMessageId = () => Number(window.__STMINI_INIT__?.currentMessageId ?? -1);
            const getLastMessageId = () => Number(window.__STMINI_INIT__?.lastMessageId ?? -1);
            const generateRaw = options => generate(options);
            const substitudeMacros = text => String(text ?? '')
              .replace(/\{\{char\}\}/gi, String(window.__STMINI_INIT__?.characterName ?? ''))
              .replace(/\{\{user\}\}/gi, String(window.__STMINI_INIT__?.userName ?? 'You'));
            const substituteMacros = substitudeMacros;
            const formatAsTavernRegexedString = text => String(text ?? '');
            const eventListeners = new Map();
            const eventOn = (name, fn) => { if (typeof fn !== 'function') return () => {}; const set = eventListeners.get(name) || new Set(); set.add(fn); eventListeners.set(name, set); return () => set.delete(fn); };
            const eventOnce = (name, fn) => { const off = eventOn(name, (...args) => { off(); fn(...args); }); return off; };
            const eventEmit = (name, payload) => { (eventListeners.get(name) || []).forEach(fn => { try { fn(payload); } catch (e) { console.error(e); } }); window.dispatchEvent(new CustomEvent(name, {detail:payload})); };
            const eventRemoveListener = (name, fn) => eventListeners.get(name)?.delete(fn);
            const eventClearAll = () => eventListeners.clear();
            window.addEventListener('xiaobai:event', e => { const d = e.detail || {}; eventEmit(d.name, d.payload); });

            const generate = options => {
              const opts = typeof options === 'string' ? {prompt:options} : (options && typeof options === 'object' ? options : {});
              const prompt = opts.prompt ?? opts.user_input ?? '';
              return request('tavern.generate', {...opts, prompt});
            };
            const createChatMessages = (messages, options) => {
              const list = Array.isArray(messages) ? messages : [messages];
              const params = {messages:list};
              if (options && options.insert_before !== undefined) params.insert_before = options.insert_before;
              return request('tavern.messages.create', params);
            };
            const getChatMessages = (range = '0', option = {}) => {
              const includeSwipes = Boolean(option && (option.include_swipes ?? option.includeSwipes));
              return request('tavern.messages.get', {range:range == null ? '0' : String(range), include_swipes:includeSwipes});
            };
            const setChatMessages = (messages, option = {}) => {
              const patches = Array.isArray(messages) ? messages : [messages];
              const params = {patches};
              if (option && option.refresh !== undefined) params.refresh = option.refresh;
              return request('tavern.messages.set', params);
            };
            const deleteChatMessages = ids => {
              const list = (Array.isArray(ids) ? ids : [ids]).map(Number).filter(Number.isFinite);
              return request('tavern.messages.delete', {message_ids:list});
            };
            const getWorldbook = name => request('tavern.worldbook.getByName', {name:String(name ?? '')});
            const getCharWorldbookNames = characterId => request('tavern.worldbook.getCharWorldbookNames',
              characterId ? {character_id:String(characterId)} : {});
            window.StminiBridge = {request};
            window.SyncReadModel = overlay;
            window.TavernHelper = {
              getContext:() => request('xiaobai.context.get'),
              variables:overlay,
              generate,
              generateRaw,
              createChatMessages,
              getChatMessages,
              setChatMessages,
              deleteChatMessages,
              triggerSlash,
              getVariables,
              replaceVariables,
              insertOrAssignVariables,
              updateVariablesWith,
              getCurrentMessageId,
              getLastMessageId,
              getWorldbook,
              getCharWorldbookNames,
            };
            window.triggerSlash = triggerSlash;
            window.getCurrentMessageId = getCurrentMessageId;
            window.getLastMessageId = getLastMessageId;
            window.getVariables = getVariables;
            window.insertOrAssignVariables = insertOrAssignVariables;
            window.replaceVariables = replaceVariables;
            window.updateVariablesWith = updateVariablesWith;
            window.generate = generate;
            window.generateRaw = generateRaw;
            window.substitudeMacros = substitudeMacros;
            window.substituteMacros = substituteMacros;
            window.formatAsTavernRegexedString = formatAsTavernRegexedString;
            window.eventOn = eventOn;
            window.eventOnce = eventOnce;
            window.eventEmit = eventEmit;
            window.eventRemoveListener = eventRemoveListener;
            window.eventClearAll = eventClearAll;
            window.tavern_events = {on:eventOn, once:eventOnce, emit:eventEmit, removeListener:eventRemoveListener, clearAll:eventClearAll};
            window.iframe_events = window.tavern_events;
            window.Mvu = {emit:(method, params) => request('tavern.mvu.' + method, params)};
            if (!window.$) {
              const jq = selector => {
                const nodes = typeof selector === 'string' ? Array.from(document.querySelectorAll(selector)) : [selector].filter(Boolean);
                return {length:nodes.length, 0:nodes[0], load(url, cb) {
                  return fetch(url).then(r => r.text()).then(async text => {
                    for (const node of nodes) {
                      node.innerHTML = text;
                      if (!window.Vue) {
                        try { const vueCode = await fetch('https://cdn.jsdelivr.net/npm/vue@2.7.16/dist/vue.min.js').then(r => r.text()); (0,eval)(vueCode); }
                        catch (e) { console.error('Vue preload failed', e); }
                      }
                      for (const s of Array.from(node.querySelectorAll('script'))) {
                        if (s.src) { const code = await fetch(s.src).then(r => r.text()); (0,eval)(code); }
                        else if (s.type === 'module') { await import(URL.createObjectURL(new Blob([s.textContent], {type:'text/javascript'}))); }
                        else { try { (0,eval)(s.textContent); } catch (e) { console.error(e); } }
                      }
                      if (cb) cb.call(node, text, 'success', null);
                    }
                    return text;
                  });
                }, html(value) { if (value === undefined) return nodes[0]?.innerHTML; nodes.forEach(n => n.innerHTML = value); return this; },
                text(value) { if (value === undefined) return nodes[0]?.textContent; nodes.forEach(n => n.textContent = value); return this; },
                on(name, fn) { nodes.forEach(n => n.addEventListener(name, fn)); return this; },
                append(value) { nodes.forEach(n => n.insertAdjacentHTML('beforeend', String(value))); return this; }};
              };
              jq.get = url => fetch(url).then(r => r.text());
              window.$ = window.jQuery = jq;
            }
            window._ = window._ || {get:(o,p,d) => String(p).split('.').reduce((v,k) => v == null ? undefined : v[k], o) ?? d,
              set:(o,p,v) => { const a=String(p).split('.'); let x=o; a.slice(0,-1).forEach(k => x=x[k] ||= {}); x[a[a.length-1]]=v; return o; },
              assign:Object.assign, merge:(a,...bs)=>Object.assign(a,...bs), cloneDeep:o=>clone(o), isEmpty:o=>!o || (Array.isArray(o) ? !o.length : !Object.keys(o).length),
              each:(o,fn)=>Object.entries(o||{}).forEach(([k,v])=>fn(v,k)), map:(o,fn)=>Object.entries(o||{}).map(([k,v])=>fn(v,k)), find:(a,fn)=>Array.from(a||[]).find(fn)};
            window.toastr = window.toastr || {success:console.log, info:console.info, warning:console.warn, error:console.error};
            if (!window.z) {
              const zSchema = () => { const s = {parse:v=>v, safeParse:v=>({success:true,data:v})};
                ['optional','nullable','default','describe','array','extend','merge','passthrough','strict','readonly','refine','transform','loose'].forEach(k => s[k] = (...args) => k === 'transform' ? s : s); return s; };
              window.z = {any:zSchema, unknown:zSchema, string:zSchema, number:zSchema, boolean:zSchema, object:zSchema, array:zSchema, record:zSchema, enum:zSchema, union:zSchema, literal:zSchema};
            }
            window.SillyTavern = {getContext:window.TavernHelper.getContext};
            window.XiaobaiX = {call:(method, params, eventId) => request(method, {...params, eventId})};
          }
    """
}
