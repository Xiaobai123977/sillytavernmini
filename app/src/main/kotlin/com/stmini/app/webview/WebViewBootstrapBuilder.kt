package com.stmini.app.webview

import kotlinx.serialization.json.JsonPrimitive

/** Two separate programs. Card code never runs in the trusted shell. */
object WebViewBootstrapBuilder {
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
                if (message?.kind !== 'request' && message?.kind !== 'stmini:height') throw new TypeError('Invalid card message');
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
            const entry = {frame, documentId:options.documentId, sourceOrigin:HOST_ORIGIN, eventIds:new Set(), eventOrder:[]};
            frame.addEventListener('load', () => {
              if (!live(frameId, entry) || entry.loaded) return;
              entry.loaded = true;
              activate(frameId, entry);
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
          installApi(hosts);
          $clientApi
        })();
    """.trimIndent()

    internal fun cardHtml(frameId: String, documentId: String, html: String): String = """
        <!doctype html><meta charset="utf-8"><script>
        (() => {
          'use strict';
          document.currentScript.remove();
          const HOST_ORIGIN = '$HOST_ORIGIN';
          const frameId = ${scriptString(frameId)};
          const documentId = ${scriptString(documentId)};
          let port = null;
          let binding = null;
          let sequence = 0;
          let contentRevision = 0;
          let heightTimer;
          let heightDirty = false;
          let settleTimer;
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
          const client = createClient(request => {
            if (!binding) throw new Error('Card bridge is unavailable');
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
            if (settleTimer !== undefined) clearTimeout(settleTimer);
            settleTimer = setTimeout(() => {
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
            heightTimer = setTimeout(() => {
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
                window.dispatchEvent(new Event('stmini:ready'));
              } else if (binding) client.receive(message);
            });
            call(startPort, port);
          }
          window.addEventListener('message', acceptInit, true);
          installApi(client);
          new MutationObserver(() => { ++contentRevision; report(); }).observe(document.documentElement,
            {subtree:true, childList:true, attributes:true, characterData:true});
          const ro = new ResizeObserver(report);
          ro.observe(document.documentElement);
          window.addEventListener('DOMContentLoaded', () => { if (document.body) ro.observe(document.body); report(); });
          if (document.fonts && document.fonts.ready) { document.fonts.ready.then(report).catch(() => {}); }
          window.addEventListener('load', () => { if (document.body) ro.observe(document.body); report(); });
          window.addEventListener('pagehide', () => {
            if (heightTimer !== undefined) clearTimeout(heightTimer);
            if (settleTimer !== undefined) clearTimeout(settleTimer);
            if (port) call(closePort, port);
          }, {once:true});
          window.parent.postMessage({type:'stmini:ready', frameId, documentId}, HOST_ORIGIN);
          $clientApi
        })();
        </script>
        $html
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
            const getVariables = option => {
              const scope = normalizeVarScope(option);
              return request('tavern.variables.get', scope).then(res => {
                if (res && typeof res === 'object') {
                  if (typeof res.revision === 'number') scopeRevs.set(varRevKey(scope), res.revision);
                  if ('variables' in res) return res.variables;
                }
                return res;
              });
            };
            const replaceVariables = (vars, option) => {
              const scope = normalizeVarScope(option);
              const payload = vars && typeof vars === 'object' ? vars : {};
              return withScopeRev(scope, rev => request('tavern.variables.replace', {...scope, variables:payload}, rev));
            };
            const insertOrAssignVariables = (vars, option) => {
              const scope = normalizeVarScope(option);
              const payload = vars && typeof vars === 'object' ? vars : {};
              return withScopeRev(scope, rev => request('tavern.variables.insertOrAssign', {...scope, variables:payload}, rev));
            };
            const triggerSlash = script => {
              const raw = String(script ?? '').trim();
              const normalized = !raw ? '' : (raw.startsWith('/') ? raw : '/' + raw);
              return request('tavern.triggerSlash', {script:normalized});
            };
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
              createChatMessages,
              getChatMessages,
              setChatMessages,
              deleteChatMessages,
              triggerSlash,
              getVariables,
              replaceVariables,
              insertOrAssignVariables,
              getWorldbook,
              getCharWorldbookNames,
            };
            window.triggerSlash = triggerSlash;
            window.getVariables = getVariables;
            window.insertOrAssignVariables = insertOrAssignVariables;
            window.replaceVariables = replaceVariables;
            window.Mvu = {emit:(method, params) => request('tavern.mvu.' + method, params)};
            window.SillyTavern = {getContext:window.TavernHelper.getContext};
            window.XiaobaiX = {call:(method, params, eventId) => request(method, {...params, eventId})};
          }
    """
}
