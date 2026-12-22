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
            clearTimeout(entry.timer);
            if (entry.channel) entry.channel.close();
            entry.frame.remove();
          };
          const hasSandbox = frame => frame.getAttribute('sandbox') === 'allow-scripts';
          const live = (frameId, entry) => frames.get(frameId) === entry && entry.frame.isConnected &&
            entry.frame.contentWindow === entry.contentWindow && hasSandbox(entry.frame);
          const drop = (frameId, entry) => {
            if (frames.get(frameId) !== entry) return;
            closeFrame(frameId);
            sendNative({kind:'drop', frameId, documentId:entry.documentId});
          };
          const activate = (frameId, entry) => {
            if (!live(frameId, entry) || !entry.loaded || !entry.sourceOrigin || entry.channel) return;
            const channel = new MessageChannel();
            entry.channel = channel.port1;
            channel.port1.onmessageerror = () => drop(frameId, entry);
            channel.port1.onmessage = event => {
              if (!live(frameId, entry)) return;
              const message = event.data;
              if (!entry.proved) {
                if (!message || message.kind !== 'proof' || message.proof !== entry.proof) return drop(frameId, entry);
                entry.proved = true;
                sendNative({kind:'activate', frameId, documentId:entry.documentId, sourceOrigin:entry.sourceOrigin});
                return;
              }
              if (!entry.binding) return;
              try {
                if (message?.kind !== 'request' && message?.kind !== 'stmini:height') throw new TypeError('Invalid card message');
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
            // Opaque origin has no serializable target origin. Send only the port until the document proves its identity.
            const transfer = {type:'stmini:init', frameId};
            entry.contentWindow.postMessage(transfer, '*', [channel.port2]);
          };
          const createSandboxedFrame = (frameId, html, options) => {
            if (options.sandbox !== undefined && options.sandbox !== 'allow-scripts') throw new Error('Forbidden sandbox flags');
            const url = new URL(html.url);
            if (url.origin !== '$CARD_ORIGIN' || url.pathname !== '/card/' + options.documentId || url.search || url.hash) {
              throw new Error('Invalid card document');
            }
            closeFrame(frameId);
            placeholders.get(frameId)?.remove();
            placeholders.delete(frameId);
            const frame = document.createElement('iframe');
            frame.setAttribute('sandbox', 'allow-scripts');
            frame.referrerPolicy = 'no-referrer';
            frame.style.cssText = 'display:block;width:100%;height:80px;border:0';
            const entry = {frame, documentId:options.documentId, proof:options.proof, eventIds:new Set(), eventOrder:[]};
            frame.addEventListener('load', () => {
              if (!live(frameId, entry) || entry.loaded) return drop(frameId, entry);
              entry.loaded = true;
              activate(frameId, entry);
            });
            frame.src = url.href;
            root.appendChild(frame);
            entry.contentWindow = frame.contentWindow;
            if (!hasSandbox(frame) || !entry.contentWindow) {
              frame.remove();
              throw new Error('Unusable sandbox');
            }
            frames.set(frameId, entry);
            entry.timer = setTimeout(() => drop(frameId, entry), 10000);
          };
          const placeholders = new Map();
          new MutationObserver(() => {
            for (const [frameId, entry] of frames) {
              if (!live(frameId, entry)) drop(frameId, entry);
            }
          }).observe(root, {childList:true, subtree:true, attributes:true, attributeFilter:['sandbox']});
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
                  try { createSandboxedFrame(frameId, message.html, message.options); }
                  catch (error) {
                    console.error('Sandbox registration rejected', error);
                    sendNative({kind:'drop', frameId, documentId:message.options.documentId});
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
                  if (!entry || !live(frameId, entry) || !entry.proved || entry.binding || entry.documentId !== message.documentId) break;
                  clearTimeout(entry.timer);
                  entry.binding = message.auth;
                  entry.channel.postMessage({kind:'binding', auth:entry.binding});
                  break;
                case 'height':
                  if (entry && live(frameId, entry) && entry.documentId === message.documentId &&
                      entry.binding?.tokenGeneration === message.tokenGeneration) entry.frame.style.height = message.height + 'px';
                  break;
                case 'event':
                  if (entry && live(frameId, entry) && entry.documentId === message.documentId &&
                      entry.binding?.tokenGeneration === message.tokenGeneration) {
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
                  else if (entry && live(frameId, entry) && entry.documentId === message.documentId &&
                      entry.binding?.tokenGeneration === message.tokenGeneration) entry.channel.postMessage(message.response);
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
            const message = event.data;
            if (!message || message.type !== 'stmini:ready') return;
            const registered = frames.get(message.frameId);
            if (!registered || event.source !== registered.contentWindow || event.origin !== 'null' || event.ports.length !== 0 ||
                !live(message.frameId, registered) || message.documentId !== registered.documentId || registered.sourceOrigin) return;
            registered.sourceOrigin = event.origin;
            activate(message.frameId, registered);
          });
          window.postMessage('stmini:host-origin', HOST_ORIGIN);
          installApi(hosts);
          $clientApi
        })();
    """.trimIndent()

    internal fun cardHtml(frameId: String, documentId: String, proof: String, html: String): String = """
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
          const report = () => {
            if (!binding || heightTimer !== undefined) return;
            heightTimer = setTimeout(() => {
              heightTimer = undefined;
              const height = Math.ceil(document.body?.scrollHeight ?? document.documentElement.scrollHeight);
              call(postPort, port, {kind:'stmini:height', request:{height, sequence:++sequence, contentRevision}});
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
            call(postPort, port, {kind:'proof', proof:${scriptString(proof)}});
          }
          window.addEventListener('message', acceptInit, true);
          installApi(client);
          new MutationObserver(() => { ++contentRevision; report(); }).observe(document.documentElement,
            {subtree:true, childList:true, attributes:true, characterData:true});
          new ResizeObserver(report).observe(document.documentElement);
          window.addEventListener('load', report);
          window.addEventListener('pagehide', () => { if (port) call(closePort, port); }, {once:true});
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
                  const timer = setTimeout(() => { pending.delete(requestId); reject(new Error('Bridge response timed out')); }, 20000);
                  pending.set(requestId, {resolve, reject, timer});
                  try { send({requestId, method, params, baseRevision}); }
                  catch (error) { pending.delete(requestId); clearTimeout(timer); reject(error); }
                });
              },
              receive(response) {
                if (response?.kind === 'event') { onEvent(response); return; }
                const item = pending.get(response?.requestId);
                if (!item) { if (response?.status !== 'OK') console.error('Bridge response', response); return; }
                clearTimeout(item.timer);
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
            window.StminiBridge = {request};
            window.SyncReadModel = overlay;
            window.TavernHelper = {getContext:() => request('xiaobai.context.get'), variables:overlay};
            window.Mvu = {emit:(method, params) => request('tavern.mvu.' + method, params)};
            window.SillyTavern = {getContext:window.TavernHelper.getContext};
            window.XiaobaiX = {call:(method, params, eventId) => request(method, {...params, eventId})};
          }
    """
}
