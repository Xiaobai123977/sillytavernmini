package com.stmini.app.webview

/** Builds the trusted host bridge bootstrap. It contains no wildcard postMessage target. */
object WebViewBootstrapBuilder {
    fun build(): String = """
        (() => {
          'use strict';
          const frames = new Map();
          let nativePort = null;
          let requestSequence = 0;
          const pending = new Map();
          const seenEventIds = new Set();
          const local = new Map();
          const commits = [];
          let flushing = false;
          const sendNative = value => { if (nativePort) nativePort.postMessage(JSON.stringify(value)); };
          const flush = async () => {
            if (flushing) return;
            flushing = true;
            try {
              while (commits.length) {
                const item = commits[0];
                try {
                  const result = await requestNative(item.method, item.params);
                  item.resolve(result);
                  commits.shift();
                } catch (error) {
                  if (error && error.code === 'commit_failed') {
                    local.set(item.key, item.before);
                    commits.shift();
                    item.reject(error);
                  } else { break; }
                }
              }
            } finally { flushing = false; }
          };
          const requestNative = (method, params) => new Promise((resolve, reject) => {
            const requestId = 'web-' + (++requestSequence);
            pending.set(requestId, { resolve, reject });
            sendNative({kind:'request', requestId, method, params});
          });
          const overlay = {
            read(key) { return local.get(key); },
            write(key, value, method='tavern.variables.update', params={}) {
              const before = local.get(key);
              local.set(key, value);
              return new Promise((resolve, reject) => {
                commits.push({key, before, method, params, resolve, reject});
                queueMicrotask(flush);
              });
            },
            readWriteRead(key, value, method, params) {
              const commit = this.write(key, value, method, params);
              return { value: this.read(key), committed: commit };
            }
          };
          const installFrame = (frameId, frame, generation) => {
            const prior = frames.get(frameId);
            const channel = new MessageChannel();
            const tokenGeneration = generation || ((prior && prior.tokenGeneration) || 0) + 1;
            const frameToken = crypto.randomUUID();
            const registered = {contentWindow:frame.contentWindow, windowProxyId:crypto.randomUUID(), messagePort:channel.port1, frameToken, tokenGeneration};
            if (prior) prior.messagePort.close();
            frames.set(frameId, registered);
            channel.port1.onmessage = event => {
              const message = event.data;
              if (message && message.requestId && pending.has(message.requestId)) {
                const entry = pending.get(message.requestId); pending.delete(message.requestId);
                if (message.status === 'OK') entry.resolve(message.payload);
                else entry.reject({code:message.errorCode || 'commit_failed', message:message.errorMessage});
                return;
              }
              if (message && message.eventId) {
                if (seenEventIds.has(message.eventId)) return;
                seenEventIds.add(message.eventId);
                if (seenEventIds.size > 2048) seenEventIds.delete(seenEventIds.values().next().value);
                window.dispatchEvent(new CustomEvent('xiaobaix-context', {detail:message}));
              }
            };
            channel.port1.start();
            frame.addEventListener('load', () => {
              const current = frames.get(frameId);
              if (current !== registered) return;
              current.messagePort.close();
              installFrame(frameId, frame, current.tokenGeneration + 1);
            }, {once:true});
            const transfer = {type:'stmini:init', frameId, frameToken, tokenGeneration, port:channel.port2};
            frame.contentWindow.postMessage(transfer, 'null', [channel.port2]);
            return registered;
          };
          window.addEventListener('message', event => {
            const frameId = event.data && event.data.frameId;
            const registered = frames.get(frameId);
            if (!registered || event.source !== registered.contentWindow) return;
            if (!event.ports || event.ports.length !== 1) return;
            const port = event.ports[0];
            port.onmessage = messageEvent => sendNative({frameId, windowProxyId:registered.windowProxyId, frameToken:registered.frameToken, tokenGeneration:registered.tokenGeneration, data:messageEvent.data});
            port.start();
          });
          window.StminiBridge = {attachNativePort(port) { nativePort = port; port.onmessage = event => {
            let message; try { message = JSON.parse(event.data); } catch (_) { return; }
            const frame = frames.get(message.frameId);
            if (!frame || message.tokenGeneration !== frame.tokenGeneration) return;
            frame.messagePort.postMessage(message);
          }; port.start(); }, installFrame, overlay};
          window.SyncReadModel = {read:key => overlay.read(key), write:(key,value,method,params) => overlay.write(key,value,method,params), readWriteRead:(key,value,method,params) => overlay.readWriteRead(key,value,method,params)};
          window.TavernHelper = {getContext:() => requestNative('tavern.context.get', {}), get variables(){return window.SyncReadModel;}};
          window.Mvu = {emit:(method,params) => requestNative('tavern.mvu.' + method, params)};
          window.SillyTavern = {getContext:() => requestNative('tavern.context.get', {})};
          window.XiaobaiX = {call:(method,params,eventId) => requestNative(method, { ...params, eventId:eventId || crypto.randomUUID() })};
          let heightSequence = 0;
          let contentRevision = 0;
          const reportHeight = () => {
            const height = Math.ceil(Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0));
            window.parent.postMessage({type:'stmini:height', height, sequence:++heightSequence, contentRevision}, 'https://host.stmini.local');
          };
          if (typeof ResizeObserver !== 'undefined') new ResizeObserver(reportHeight).observe(document.documentElement);
          window.addEventListener('load', reportHeight);
        })();
    """.trimIndent()
}
