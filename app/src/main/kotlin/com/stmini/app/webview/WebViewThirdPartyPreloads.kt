package com.stmini.app.webview

/**
 * Offline, zero-network-dependency third-party runtime preloads mounted synchronously
 * before any character card script runs:
 * - `globalThis.YAML` / `window.YAML` (`parse`, `stringify`, `parseDocument`)
 * - `globalThis.z` / `window.z` / `window.zod` / `window.Zod` (Zod-compatible validation & coercion)
 * - `globalThis.$` / `globalThis.jQuery` / `window.$` / `window.jQuery` (enhanced DOM/events/AJAX compatibility)
 */
object WebViewThirdPartyPreloads {

    fun buildAllPreloadsScript(): String = buildString {
        append(buildYamlScript())
        append("\n")
        append(buildZodScript())
        append("\n")
        append(buildJQueryScript())
    }

    fun buildYamlScript(): String = """
        (function installStminiYaml(globalObj) {
          'use strict';
          const MAX_DEPTH = 64;

          function stripComment(str) {
            let inSingle = false;
            let inDouble = false;
            for (let i = 0; i < str.length; i++) {
              const ch = str[i];
              if (inSingle) {
                if (ch === "'") {
                  if (str[i + 1] === "'") { i++; continue; }
                  inSingle = false;
                }
              } else if (inDouble) {
                if (ch === '\\') { i++; continue; }
                if (ch === '"') inDouble = false;
              } else {
                if (ch === "'") inSingle = true;
                else if (ch === '"') inDouble = true;
                else if (ch === '#' && (i === 0 || str[i - 1] === ' ' || str[i - 1] === '\t')) {
                  return str.slice(0, i).trimEnd();
                }
              }
            }
            return str.trimEnd();
          }

          function unescapeDoubleQuoted(raw) {
            let out = '';
            for (let i = 0; i < raw.length; i++) {
              const ch = raw[i];
              if (ch !== '\\') { out += ch; continue; }
              i++;
              if (i >= raw.length) { out += '\\'; break; }
              const esc = raw[i];
              switch (esc) {
                case 'n': out += '\n'; break;
                case 'r': out += '\r'; break;
                case 't': out += '\t'; break;
                case 'b': out += '\b'; break;
                case 'f': out += '\f'; break;
                case '0': out += '\0'; break;
                case '\\': out += '\\'; break;
                case '"': out += '"'; break;
                case '/': out += '/'; break;
                case 'x': {
                  const hex = raw.slice(i + 1, i + 3);
                  if (/^[0-9a-fA-F]{2}$/.test(hex)) { out += String.fromCharCode(parseInt(hex, 16)); i += 2; }
                  else out += '\\x';
                  break;
                }
                case 'u': {
                  const hex = raw.slice(i + 1, i + 5);
                  if (/^[0-9a-fA-F]{4}$/.test(hex)) { out += String.fromCharCode(parseInt(hex, 16)); i += 4; }
                  else out += '\\u';
                  break;
                }
                case 'U': {
                  const hex = raw.slice(i + 1, i + 9);
                  if (/^[0-9a-fA-F]{8}$/.test(hex)) { out += String.fromCodePoint(parseInt(hex, 16)); i += 8; }
                  else out += '\\U';
                  break;
                }
                default: out += esc; break;
              }
            }
            return out;
          }

          function parseScalar(raw) {
            const s = raw.trim();
            if (s === '' || s === 'null' || s === 'Null' || s === 'NULL' || s === '~') return null;
            if (s === 'true' || s === 'True' || s === 'TRUE') return true;
            if (s === 'false' || s === 'False' || s === 'FALSE') return false;
            if (s === '.inf' || s === '+.inf' || s === '.Inf' || s === '+.Inf' || s === '.INF' || s === '+.INF') return Infinity;
            if (s === '-.inf' || s === '-.Inf' || s === '-.INF') return -Infinity;
            if (s === '.nan' || s === '.NaN' || s === '.NAN') return NaN;
            if (s.length >= 2 && s[0] === "'" && s[s.length - 1] === "'") {
              return s.slice(1, -1).replace(/''/g, "'");
            }
            if (s.length >= 2 && s[0] === '"' && s[s.length - 1] === '"') {
              return unescapeDoubleQuoted(s.slice(1, -1));
            }
            if (/^[+-]?0x[0-9a-fA-F_]+$/.test(s)) {
              const neg = s[0] === '-';
              const body = s.replace(/^[+-]?0x/, '').replace(/_/g, '');
              const val = parseInt(body, 16);
              return neg ? -val : val;
            }
            if (/^[+-]?0o[0-7_]+$/.test(s)) {
              const neg = s[0] === '-';
              const body = s.replace(/^[+-]?0o/, '').replace(/_/g, '');
              const val = parseInt(body, 8);
              return neg ? -val : val;
            }
            if (/^[+-]?(?:0|[1-9][0-9_]*)$/.test(s)) {
              const n = Number(s.replace(/_/g, ''));
              if (Number.isSafeInteger(n)) return n;
            }
            if (/^[+-]?(?:\d[\d_]*\.\d*|\.\d[\d_]*)(?:[eE][+-]?\d+)?$/.test(s) || /^[+-]?\d[\d_]*[eE][+-]?\d+$/.test(s)) {
              const n = Number(s.replace(/_/g, ''));
              if (!Number.isNaN(n)) return n;
            }
            return s;
          }

          function parseFlowValue(str, startPos, depth) {
            if (depth > MAX_DEPTH) throw new Error('YAML maximum nesting depth exceeded');
            let pos = startPos;
            const len = str.length;
            const skipWs = () => {
              while (pos < len && (str[pos] === ' ' || str[pos] === '\t' || str[pos] === '\n' || str[pos] === '\r')) pos++;
            };
            skipWs();
            if (pos >= len) return {value: null, pos};
            const ch = str[pos];
            if (ch === '[') {
              pos++;
              const arr = [];
              skipWs();
              if (pos < len && str[pos] === ']') return {value: arr, pos: pos + 1};
              while (pos < len) {
                skipWs();
                if (pos < len && str[pos] === ']') { pos++; break; }
                const item = parseFlowValue(str, pos, depth + 1);
                arr.push(item.value);
                pos = item.pos;
                skipWs();
                if (pos < len && str[pos] === ',') { pos++; skipWs(); if (pos < len && str[pos] === ']') { pos++; break; } continue; }
                if (pos < len && str[pos] === ']') { pos++; break; }
                throw new Error('YAML expected "," or "]" in flow sequence');
              }
              return {value: arr, pos};
            }
            if (ch === '{') {
              pos++;
              const obj = {};
              skipWs();
              if (pos < len && str[pos] === '}') return {value: obj, pos: pos + 1};
              while (pos < len) {
                skipWs();
                if (pos < len && str[pos] === '}') { pos++; break; }
                const keyRes = parseFlowKey(str, pos);
                pos = keyRes.pos;
                skipWs();
                let val = null;
                if (pos < len && str[pos] === ':') {
                  pos++;
                  skipWs();
                  if (pos < len && str[pos] !== ',' && str[pos] !== '}') {
                    const valRes = parseFlowValue(str, pos, depth + 1);
                    val = valRes.value;
                    pos = valRes.pos;
                  }
                }
                obj[String(keyRes.key)] = val;
                skipWs();
                if (pos < len && str[pos] === ',') { pos++; skipWs(); if (pos < len && str[pos] === '}') { pos++; break; } continue; }
                if (pos < len && str[pos] === '}') { pos++; break; }
                throw new Error('YAML expected "," or "}" in flow mapping');
              }
              return {value: obj, pos};
            }
            if (ch === "'" || ch === '"') {
              const end = scanQuotedEnd(str, pos);
              const token = str.slice(pos, end);
              return {value: parseScalar(token), pos: end};
            }
            const start = pos;
            while (pos < len && str[pos] !== ',' && str[pos] !== ']' && str[pos] !== '}') pos++;
            return {value: parseScalar(str.slice(start, pos)), pos};
          }

          function parseFlowKey(str, startPos) {
            let pos = startPos;
            const len = str.length;
            while (pos < len && (str[pos] === ' ' || str[pos] === '\t' || str[pos] === '\n')) pos++;
            if (pos < len && (str[pos] === "'" || str[pos] === '"')) {
              const end = scanQuotedEnd(str, pos);
              return {key: parseScalar(str.slice(pos, end)), pos: end};
            }
            const start = pos;
            while (pos < len && str[pos] !== ':' && str[pos] !== ',' && str[pos] !== '}') pos++;
            return {key: str.slice(start, pos).trim(), pos};
          }

          function scanQuotedEnd(str, startPos) {
            const quote = str[startPos];
            let pos = startPos + 1;
            while (pos < str.length) {
              const ch = str[pos];
              if (quote === "'") {
                if (ch === "'") {
                  if (str[pos + 1] === "'") { pos += 2; continue; }
                  return pos + 1;
                }
              } else {
                if (ch === '\\') { pos += 2; continue; }
                if (ch === '"') return pos + 1;
              }
              pos++;
            }
            return str.length;
          }

          function isBalancedFlow(str) {
            let depth = 0;
            let inSingle = false;
            let inDouble = false;
            for (let i = 0; i < str.length; i++) {
              const ch = str[i];
              if (inSingle) {
                if (ch === "'") { if (str[i + 1] === "'") i++; else inSingle = false; }
              } else if (inDouble) {
                if (ch === '\\') i++;
                else if (ch === '"') inDouble = false;
              } else {
                if (ch === "'") inSingle = true;
                else if (ch === '"') inDouble = true;
                else if (ch === '[' || ch === '{') depth++;
                else if (ch === ']' || ch === '}') depth--;
              }
            }
            return depth <= 0 && !inSingle && !inDouble;
          }

          function splitKeyValue(content) {
            let inSingle = false;
            let inDouble = false;
            let bracketDepth = 0;
            for (let i = 0; i < content.length; i++) {
              const ch = content[i];
              if (inSingle) {
                if (ch === "'") { if (content[i + 1] === "'") i++; else inSingle = false; }
              } else if (inDouble) {
                if (ch === '\\') i++;
                else if (ch === '"') inDouble = false;
              } else {
                if (ch === "'") inSingle = true;
                else if (ch === '"') inDouble = true;
                else if (ch === '[' || ch === '{') bracketDepth++;
                else if (ch === ']' || ch === '}') bracketDepth = Math.max(0, bracketDepth - 1);
                else if (ch === ':' && bracketDepth === 0) {
                  const next = content[i + 1];
                  if (next === undefined || next === ' ' || next === '\t') {
                    return {
                      keyRaw: content.slice(0, i).trim(),
                      valRaw: content.slice(i + 1).trim(),
                    };
                  }
                }
              }
            }
            return null;
          }

          function parseBlockScalarHeader(valRaw) {
            const m = /^([|>])([+-]?(\d+)?|(\d+)?[+-]?)$/.exec(valRaw.trim());
            if (!m) return null;
            const style = m[1];
            const mods = m[2] || '';
            const chomp = mods.includes('-') ? 'strip' : (mods.includes('+') ? 'keep' : 'clip');
            const indentMatch = /(\d+)/.exec(mods);
            const explicitIndent = indentMatch ? parseInt(indentMatch[1], 10) : 0;
            return {style, chomp, explicitIndent};
          }

          function readBlockScalar(rawLines, startIdx, parentIndent, header) {
            let idx = startIdx;
            let contentIndent = header.explicitIndent > 0 ? parentIndent + header.explicitIndent : -1;
            const collected = [];
            while (idx < rawLines.length) {
              const line = rawLines[idx];
              const trimmed = line.trim();
              if (trimmed === '') {
                collected.push('');
                idx++;
                continue;
              }
              const indent = countIndent(line);
              if (contentIndent === -1) {
                if (indent <= parentIndent) break;
                contentIndent = indent;
              } else if (indent < contentIndent) {
                break;
              }
              collected.push(line.slice(contentIndent));
              idx++;
            }
            let trailingBlanks = 0;
            while (collected.length > 0 && collected[collected.length - 1] === '') {
              collected.pop();
              trailingBlanks++;
            }
            let text;
            if (header.style === '|') {
              text = collected.join('\n');
            } else {
              // Folded scalar (>)
              const out = [];
              let prevMoreIndented = false;
              for (let i = 0; i < collected.length; i++) {
                const ln = collected[i];
                const isBlank = ln === '';
                const moreIndented = !isBlank && (ln[0] === ' ' || ln[0] === '\t');
                if (i === 0) {
                  out.push(ln);
                } else if (isBlank) {
                  out.push('\n');
                } else if (collected[i - 1] === '') {
                  if (collected[i - 2] === '' || prevMoreIndented) out.push(ln);
                  else out.push(ln);
                } else if (moreIndented || prevMoreIndented) {
                  out.push('\n' + ln);
                } else {
                  out.push(' ' + ln);
                }
                if (!isBlank) prevMoreIndented = moreIndented;
              }
              text = out.join('');
            }
            if (collected.length === 0) {
              text = header.chomp === 'keep' ? '\n'.repeat(trailingBlanks) : '';
            } else if (header.chomp === 'clip') {
              text += '\n';
            } else if (header.chomp === 'keep') {
              text += '\n'.repeat(1 + trailingBlanks);
            }
            return {value: text, nextIdx: idx};
          }

          function countIndent(line) {
            let n = 0;
            while (n < line.length && line[n] === ' ') n++;
            return n;
          }

          function nextMeaningful(rawLines, startIdx) {
            let idx = startIdx;
            while (idx < rawLines.length) {
              const stripped = stripComment(rawLines[idx]);
              const trimmed = stripped.trim();
              if (trimmed === '' || trimmed === '---') { idx++; continue; }
              if (trimmed === '...') return -1;
              return idx;
            }
            return -1;
          }

          function isSequenceLine(trimmed) {
            return trimmed === '-' || trimmed.startsWith('- ') || trimmed.startsWith('-\t');
          }

          function parseInlineOrMultilineFlow(rawLines, idx, valRaw, depth) {
            let combined = valRaw;
            let nextIdx = idx + 1;
            if ((combined.startsWith('[') || combined.startsWith('{')) && !isBalancedFlow(combined)) {
              while (nextIdx < rawLines.length && !isBalancedFlow(combined)) {
                combined += '\n' + stripComment(rawLines[nextIdx]).trim();
                nextIdx++;
              }
            }
            if (combined.startsWith('[') || combined.startsWith('{')) {
              return {value: parseFlowValue(combined, 0, depth + 1).value, nextIdx};
            }
            return {value: parseScalar(combined), nextIdx};
          }

          function parseBlock(rawLines, startIdx, minIndent, depth) {
            if (depth > MAX_DEPTH) throw new Error('YAML maximum nesting depth exceeded');
            const firstIdx = nextMeaningful(rawLines, startIdx);
            if (firstIdx === -1) return {value: null, nextIdx: rawLines.length};
            const firstLine = stripComment(rawLines[firstIdx]);
            const baseIndent = countIndent(firstLine);
            if (baseIndent < minIndent) return {value: null, nextIdx: firstIdx};
            const firstTrimmed = firstLine.trim();

            if (isSequenceLine(firstTrimmed)) {
              return parseSequence(rawLines, firstIdx, baseIndent, depth);
            }
            if (splitKeyValue(firstTrimmed) !== null) {
              return parseMapping(rawLines, firstIdx, baseIndent, depth);
            }
            return parseInlineOrMultilineFlow(rawLines, firstIdx, firstTrimmed, depth);
          }

          function parseSequence(rawLines, startIdx, baseIndent, depth) {
            const arr = [];
            let idx = startIdx;
            while (idx < rawLines.length) {
              idx = nextMeaningful(rawLines, idx);
              if (idx === -1) break;
              const line = stripComment(rawLines[idx]);
              const indent = countIndent(line);
              if (indent < baseIndent) break;
              if (indent > baseIndent) throw new Error('YAML unexpected sequence indentation');
              const trimmed = line.trim();
              if (!isSequenceLine(trimmed)) break;

              const afterDash = trimmed.slice(1).trimStart();
              if (afterDash === '') {
                const peek = nextMeaningful(rawLines, idx + 1);
                if (peek !== -1 && countIndent(stripComment(rawLines[peek])) > baseIndent) {
                  const child = parseBlock(rawLines, peek, baseIndent + 1, depth + 1);
                  arr.push(child.value);
                  idx = child.nextIdx;
                } else {
                  arr.push(null);
                  idx++;
                }
                continue;
              }

              const blockHeader = parseBlockScalarHeader(afterDash);
              if (blockHeader) {
                const scalarRes = readBlockScalar(rawLines, idx + 1, baseIndent, blockHeader);
                arr.push(scalarRes.value);
                idx = scalarRes.nextIdx;
                continue;
              }

              const dashOffset = line.indexOf('-');
              const contentCol = dashOffset + 1 + (line.slice(dashOffset + 1).length - line.slice(dashOffset + 1).trimStart().length);

              if (isSequenceLine(afterDash) || splitKeyValue(afterDash) !== null) {
                const virtualLines = rawLines.slice();
                virtualLines[idx] = ' '.repeat(contentCol) + afterDash;
                const nested = parseBlock(virtualLines, idx, contentCol, depth + 1);
                arr.push(nested.value);
                idx = nested.nextIdx;
                continue;
              }

              const inline = parseInlineOrMultilineFlow(rawLines, idx, afterDash, depth);
              arr.push(inline.value);
              idx = inline.nextIdx;
            }
            return {value: arr, nextIdx: idx === -1 ? rawLines.length : idx};
          }

          function parseMapping(rawLines, startIdx, baseIndent, depth) {
            const obj = {};
            let idx = startIdx;
            while (idx < rawLines.length) {
              idx = nextMeaningful(rawLines, idx);
              if (idx === -1) break;
              const line = stripComment(rawLines[idx]);
              const indent = countIndent(line);
              if (indent < baseIndent) break;
              if (indent > baseIndent) break;
              const trimmed = line.trim();
              if (isSequenceLine(trimmed)) break;
              const kv = splitKeyValue(trimmed);
              if (!kv) break;

              const key = String(parseScalar(kv.keyRaw) ?? '');
              if (kv.valRaw === '') {
                const peek = nextMeaningful(rawLines, idx + 1);
                if (peek !== -1) {
                  const peekLine = stripComment(rawLines[peek]);
                  const peekIndent = countIndent(peekLine);
                  const peekTrimmed = peekLine.trim();
                  if (peekIndent > baseIndent) {
                    const child = parseBlock(rawLines, peek, baseIndent + 1, depth + 1);
                    obj[key] = child.value;
                    idx = child.nextIdx;
                    continue;
                  }
                  if (peekIndent === baseIndent && isSequenceLine(peekTrimmed)) {
                    const child = parseSequence(rawLines, peek, baseIndent, depth + 1);
                    obj[key] = child.value;
                    idx = child.nextIdx;
                    continue;
                  }
                }
                obj[key] = null;
                idx++;
                continue;
              }

              const blockHeader = parseBlockScalarHeader(kv.valRaw);
              if (blockHeader) {
                const scalarRes = readBlockScalar(rawLines, idx + 1, baseIndent, blockHeader);
                obj[key] = scalarRes.value;
                idx = scalarRes.nextIdx;
                continue;
              }

              const inline = parseInlineOrMultilineFlow(rawLines, idx, kv.valRaw, depth);
              obj[key] = inline.value;
              idx = inline.nextIdx;
            }
            return {value: obj, nextIdx: idx === -1 ? rawLines.length : idx};
          }

          function parse(text) {
            if (text == null) return null;
            const normalized = String(text).replace(/\r\n?/g, '\n');
            if (normalized.trim() === '') return null;
            const rawLines = normalized.split('\n');
            return parseBlock(rawLines, 0, 0, 0).value;
          }

          function needsQuoting(str) {
            if (str === '') return true;
            if (/^\s|\s$/.test(str)) return true;
            if (/^(?:true|false|null|~|\.inf|[+-]\.inf|\.nan)$/i.test(str)) return true;
            if (/^[+-]?(?:0x[0-9a-f_]+|0o[0-7_]+|\d[\d_]*(?:\.\d*)?(?:[eE][+-]?\d+)?|\.\d[\d_]*(?:[eE][+-]?\d+)?)$/i.test(str)) return true;
            if (/^[-?:,\[\]{}#&*!|>'"%@`]/.test(str)) return true;
            if (/:(?:\s|$)|\s#/.test(str)) return true;
            if (/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(str)) return true;
            return false;
          }

          function formatKey(key) {
            const s = String(key);
            return needsQuoting(s) || s.includes('\n') ? JSON.stringify(s) : s;
          }

          function stringifyNode(val, level, indentSize, seen) {
            const pad = ' '.repeat(level * indentSize);
            if (val === null || val === undefined) return 'null';
            if (typeof val === 'boolean') return val ? 'true' : 'false';
            if (typeof val === 'number') {
              if (Number.isNaN(val)) return '.nan';
              if (val === Infinity) return '.inf';
              if (val === -Infinity) return '-.inf';
              return String(val);
            }
            if (typeof val === 'string') {
              if (val.includes('\n') && !/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(val)) {
                const chomp = val.endsWith('\n') ? '|' : '|-';
                const body = (val.endsWith('\n') ? val.slice(0, -1) : val)
                  .split('\n')
                  .map(ln => (ln === '' ? '' : ' '.repeat((level + 1) * indentSize) + ln))
                  .join('\n');
                return chomp + '\n' + body;
              }
              return needsQuoting(val) ? JSON.stringify(val) : val;
            }
            if (typeof val !== 'object') return JSON.stringify(String(val));
            if (seen.has(val)) throw new TypeError('YAML cannot stringify circular structure');
            if (level > MAX_DEPTH) throw new Error('YAML maximum stringify depth exceeded');

            seen.add(val);
            try {
              if (Array.isArray(val)) {
                if (val.length === 0) return '[]';
                return val.map(item => {
                  if (item !== null && typeof item === 'object' && !(Array.isArray(item) && item.length === 0) &&
                      !(!Array.isArray(item) && Object.keys(item).length === 0)) {
                    const nested = stringifyNode(item, level + 1, indentSize, seen);
                    return pad + '-\n' + nested;
                  }
                  const rendered = stringifyNode(item, level + 1, indentSize, seen);
                  return pad + '- ' + rendered;
                }).join('\n');
              }
              const entries = Object.entries(val).filter(([, v]) => v !== undefined);
              if (entries.length === 0) return '{}';
              return entries.map(([k, v]) => {
                const fk = formatKey(k);
                if (v !== null && typeof v === 'object') {
                  if ((Array.isArray(v) && v.length === 0) || (!Array.isArray(v) && Object.keys(v).length === 0)) {
                    return pad + fk + ': ' + (Array.isArray(v) ? '[]' : '{}');
                  }
                  return pad + fk + ':\n' + stringifyNode(v, level + 1, indentSize, seen);
                }
                return pad + fk + ': ' + stringifyNode(v, level, indentSize, seen);
              }).join('\n');
            } finally {
              seen.delete(val);
            }
          }

          function stringify(value, options) {
            const indentSize = Math.max(1, Math.min(8, Number(options && options.indent) || 2));
            return stringifyNode(value, 0, indentSize, new Set());
          }

          function parseDocument(text) {
            const data = parse(text);
            return {contents: data, errors: [], warnings: [], toJS: () => data, toJSON: () => data, toString: () => stringify(data)};
          }

          const YAML = {parse, stringify, parseDocument};
          globalObj.YAML = YAML;
          if (typeof window !== 'undefined') window.YAML = YAML;
        })(typeof globalThis !== 'undefined' ? globalThis : window);
    """.trimIndent()

    fun buildZodScript(): String = """
        (function installStminiZod(globalObj) {
          'use strict';

          class ZodError extends Error {
            constructor(issues) {
              const list = Array.isArray(issues) ? issues : [];
              super(JSON.stringify(list, null, 2));
              this.name = 'ZodError';
              this.issues = list;
              this.errors = list;
            }
            flatten() {
              const formErrors = [];
              const fieldErrors = {};
              for (const issue of this.issues) {
                if (!issue.path || issue.path.length === 0) {
                  formErrors.push(issue.message);
                } else {
                  const key = String(issue.path[0]);
                  (fieldErrors[key] ||= []).push(issue.message);
                }
              }
              return {formErrors, fieldErrors};
            }
            format() {
              const root = {_errors: []};
              for (const issue of this.issues) {
                let cur = root;
                for (const seg of (issue.path || [])) {
                  cur[seg] ||= {_errors: []};
                  cur = cur[seg];
                }
                cur._errors.push(issue.message);
              }
              return root;
            }
          }

          const ok = value => ({ok: true, value});
          const fail = (path, message, code = 'custom', extra = {}) => ({
            ok: false,
            issues: [{code, path: path.slice(), message, ...extra}],
          });
          const failMany = issues => ({ok: false, issues});

          class ZodType {
            constructor(def = {}) {
              this._def = def;
              this.description = def.description;
            }
            _clone(extraDef = {}) {
              const next = Object.create(Object.getPrototypeOf(this));
              next._def = {...this._def, ...extraDef};
              next.description = next._def.description;
              return next;
            }
            _parse(input, path) { return ok(input); }
            parse(input) {
              const res = this._parse(input, []);
              if (!res.ok) throw new ZodError(res.issues);
              return res.value;
            }
            safeParse(input) {
              const res = this._parse(input, []);
              return res.ok ? {success: true, data: res.value} : {success: false, error: new ZodError(res.issues)};
            }
            parseAsync(input) {
              try { return Promise.resolve(this.parse(input)); }
              catch (err) { return Promise.reject(err); }
            }
            safeParseAsync(input) {
              return Promise.resolve(this.safeParse(input));
            }
            optional() { return new ZodOptional(this); }
            nullable() { return new ZodNullable(this); }
            nullish() { return this.nullable().optional(); }
            default(valueOrFn) { return new ZodDefault(this, valueOrFn); }
            catch(valueOrFn) { return new ZodCatch(this, valueOrFn); }
            describe(description) { return this._clone({description}); }
            transform(fn) { return new ZodEffects(this, {kind: 'transform', fn}); }
            refine(check, params) {
              const opts = typeof params === 'string' ? {message: params} : (params || {});
              return new ZodEffects(this, {kind: 'refine', check, message: opts.message || 'Invalid input', path: opts.path || []});
            }
            superRefine(fn) { return new ZodEffects(this, {kind: 'superRefine', fn}); }
            pipe(target) { return new ZodPipeline(this, target); }
            or(other) { return new ZodUnion([this, other]); }
            and(other) { return new ZodIntersection(this, other); }
            array() { return new ZodArray(this); }
            readonly() { return this._clone({readonly: true}); }
            brand() { return this._clone(); }
          }

          class ZodOptional extends ZodType {
            constructor(inner) { super({typeName: 'ZodOptional', inner}); this._inner = inner; }
            unwrap() { return this._inner; }
            _parse(input, path) { return input === undefined ? ok(undefined) : this._inner._parse(input, path); }
          }

          class ZodNullable extends ZodType {
            constructor(inner) { super({typeName: 'ZodNullable', inner}); this._inner = inner; }
            unwrap() { return this._inner; }
            _parse(input, path) { return input === null ? ok(null) : this._inner._parse(input, path); }
          }

          class ZodDefault extends ZodType {
            constructor(inner, defaultVal) { super({typeName: 'ZodDefault', inner, defaultVal}); this._inner = inner; this._defaultVal = defaultVal; }
            removeDefault() { return this._inner; }
            _parse(input, path) {
              if (input === undefined) {
                return ok(typeof this._defaultVal === 'function' ? this._defaultVal() : this._defaultVal);
              }
              return this._inner._parse(input, path);
            }
          }

          class ZodCatch extends ZodType {
            constructor(inner, catchVal) { super({typeName: 'ZodCatch', inner, catchVal}); this._inner = inner; this._catchVal = catchVal; }
            _parse(input, path) {
              const res = this._inner._parse(input, path);
              if (res.ok) return res;
              return ok(typeof this._catchVal === 'function' ? this._catchVal({error: new ZodError(res.issues), input}) : this._catchVal);
            }
          }

          class ZodEffects extends ZodType {
            constructor(inner, effect) { super({typeName: 'ZodEffects', inner, effect}); this._inner = inner; this._effect = effect; }
            innerType() { return this._inner; }
            _parse(input, path) {
              const res = this._inner._parse(input, path);
              if (!res.ok) return res;
              const eff = this._effect;
              if (eff.kind === 'transform') {
                const extraIssues = [];
                const ctx = {addIssue: issue => extraIssues.push({code: 'custom', path: path.concat(issue.path || []), message: issue.message || 'Invalid input'})};
                try {
                  const out = eff.fn(res.value, ctx);
                  return extraIssues.length ? failMany(extraIssues) : ok(out);
                } catch (e) {
                  return fail(path, e && e.message ? e.message : 'Transform failed');
                }
              }
              if (eff.kind === 'refine') {
                if (!eff.check(res.value)) return fail(path.concat(eff.path), eff.message);
                return res;
              }
              if (eff.kind === 'superRefine') {
                const extraIssues = [];
                eff.fn(res.value, {
                  addIssue: issue => extraIssues.push({code: issue.code || 'custom', path: path.concat(issue.path || []), message: issue.message || 'Invalid input'}),
                });
                return extraIssues.length ? failMany(extraIssues) : res;
              }
              return res;
            }
          }

          class ZodPipeline extends ZodType {
            constructor(inSchema, outSchema) { super({typeName: 'ZodPipeline'}); this._in = inSchema; this._out = outSchema; }
            _parse(input, path) {
              const first = this._in._parse(input, path);
              return first.ok ? this._out._parse(first.value, path) : first;
            }
          }

          class ZodString extends ZodType {
            constructor(def = {}) { super({typeName: 'ZodString', checks: [], coerce: false, ...def}); }
            _addCheck(check) { return this._clone({checks: this._def.checks.concat([check])}); }
            min(n, msg) { return this._addCheck({kind: 'min', value: n, message: msg || ('String must contain at least ' + n + ' character(s)')}); }
            max(n, msg) { return this._addCheck({kind: 'max', value: n, message: msg || ('String must contain at most ' + n + ' character(s)')}); }
            length(n, msg) { return this._addCheck({kind: 'length', value: n, message: msg || ('String must contain exactly ' + n + ' character(s)')}); }
            nonempty(msg) { return this.min(1, msg || 'String must not be empty'); }
            regex(re, msg) { return this._addCheck({kind: 'regex', value: re, message: msg || 'Invalid string format'}); }
            email(msg) { return this.regex(/^[^\s@]+@[^\s@]+\.[^\s@]+$/, msg || 'Invalid email'); }
            url(msg) { return this._addCheck({kind: 'url', message: msg || 'Invalid url'}); }
            startsWith(s, msg) { return this._addCheck({kind: 'startsWith', value: s, message: msg || ('Must start with "' + s + '"')}); }
            endsWith(s, msg) { return this._addCheck({kind: 'endsWith', value: s, message: msg || ('Must end with "' + s + '"')}); }
            includes(s, msg) { return this._addCheck({kind: 'includes', value: s, message: msg || ('Must include "' + s + '"')}); }
            trim() { return this._addCheck({kind: 'trim'}); }
            toLowerCase() { return this._addCheck({kind: 'toLowerCase'}); }
            toUpperCase() { return this._addCheck({kind: 'toUpperCase'}); }
            _parse(input, path) {
              let val = this._def.coerce ? String(input) : input;
              if (typeof val !== 'string') return fail(path, 'Expected string, received ' + typeof val, 'invalid_type');
              const issues = [];
              for (const c of this._def.checks) {
                if (c.kind === 'trim') val = val.trim();
                else if (c.kind === 'toLowerCase') val = val.toLowerCase();
                else if (c.kind === 'toUpperCase') val = val.toUpperCase();
                else if (c.kind === 'min' && val.length < c.value) issues.push({code: 'too_small', path: path.slice(), message: c.message});
                else if (c.kind === 'max' && val.length > c.value) issues.push({code: 'too_big', path: path.slice(), message: c.message});
                else if (c.kind === 'length' && val.length !== c.value) issues.push({code: 'invalid_string', path: path.slice(), message: c.message});
                else if (c.kind === 'regex' && !c.value.test(val)) issues.push({code: 'invalid_string', path: path.slice(), message: c.message});
                else if (c.kind === 'startsWith' && !val.startsWith(c.value)) issues.push({code: 'invalid_string', path: path.slice(), message: c.message});
                else if (c.kind === 'endsWith' && !val.endsWith(c.value)) issues.push({code: 'invalid_string', path: path.slice(), message: c.message});
                else if (c.kind === 'includes' && !val.includes(c.value)) issues.push({code: 'invalid_string', path: path.slice(), message: c.message});
                else if (c.kind === 'url') { try { new URL(val); } catch (_) { issues.push({code: 'invalid_string', path: path.slice(), message: c.message}); } }
              }
              return issues.length ? failMany(issues) : ok(val);
            }
          }

          class ZodNumber extends ZodType {
            constructor(def = {}) { super({typeName: 'ZodNumber', checks: [], coerce: false, ...def}); }
            _addCheck(check) { return this._clone({checks: this._def.checks.concat([check])}); }
            min(n, msg) { return this._addCheck({kind: 'gte', value: n, message: msg || ('Number must be >= ' + n)}); }
            gte(n, msg) { return this.min(n, msg); }
            gt(n, msg) { return this._addCheck({kind: 'gt', value: n, message: msg || ('Number must be > ' + n)}); }
            max(n, msg) { return this._addCheck({kind: 'lte', value: n, message: msg || ('Number must be <= ' + n)}); }
            lte(n, msg) { return this.max(n, msg); }
            lt(n, msg) { return this._addCheck({kind: 'lt', value: n, message: msg || ('Number must be < ' + n)}); }
            int(msg) { return this._addCheck({kind: 'int', message: msg || 'Expected integer'}); }
            positive(msg) { return this.gt(0, msg || 'Number must be > 0'); }
            nonnegative(msg) { return this.gte(0, msg || 'Number must be >= 0'); }
            negative(msg) { return this.lt(0, msg || 'Number must be < 0'); }
            nonpositive(msg) { return this.lte(0, msg || 'Number must be <= 0'); }
            finite(msg) { return this._addCheck({kind: 'finite', message: msg || 'Number must be finite'}); }
            safe(msg) { return this.gte(Number.MIN_SAFE_INTEGER, msg).lte(Number.MAX_SAFE_INTEGER, msg); }
            multipleOf(n, msg) { return this._addCheck({kind: 'multipleOf', value: n, message: msg || ('Number must be multiple of ' + n)}); }
            _parse(input, path) {
              const val = this._def.coerce ? Number(input) : input;
              if (typeof val !== 'number' || Number.isNaN(val)) return fail(path, 'Expected number, received ' + typeof input, 'invalid_type');
              const issues = [];
              for (const c of this._def.checks) {
                if (c.kind === 'gte' && !(val >= c.value)) issues.push({code: 'too_small', path: path.slice(), message: c.message});
                else if (c.kind === 'gt' && !(val > c.value)) issues.push({code: 'too_small', path: path.slice(), message: c.message});
                else if (c.kind === 'lte' && !(val <= c.value)) issues.push({code: 'too_big', path: path.slice(), message: c.message});
                else if (c.kind === 'lt' && !(val < c.value)) issues.push({code: 'too_big', path: path.slice(), message: c.message});
                else if (c.kind === 'int' && !Number.isInteger(val)) issues.push({code: 'invalid_type', path: path.slice(), message: c.message});
                else if (c.kind === 'finite' && !Number.isFinite(val)) issues.push({code: 'not_finite', path: path.slice(), message: c.message});
                else if (c.kind === 'multipleOf' && c.value !== 0 && Math.abs(val % c.value) > 1e-9) issues.push({code: 'not_multiple_of', path: path.slice(), message: c.message});
              }
              return issues.length ? failMany(issues) : ok(val);
            }
          }

          class ZodBoolean extends ZodType {
            constructor(def = {}) { super({typeName: 'ZodBoolean', coerce: false, ...def}); }
            _parse(input, path) {
              const val = this._def.coerce ? Boolean(input) : input;
              return typeof val === 'boolean' ? ok(val) : fail(path, 'Expected boolean, received ' + typeof input, 'invalid_type');
            }
          }

          class ZodBigInt extends ZodType {
            constructor(def = {}) { super({typeName: 'ZodBigInt', coerce: false, ...def}); }
            _parse(input, path) {
              if (this._def.coerce) {
                try { return ok(BigInt(input)); } catch (_) { return fail(path, 'Cannot coerce to bigint', 'invalid_type'); }
              }
              return typeof input === 'bigint' ? ok(input) : fail(path, 'Expected bigint', 'invalid_type');
            }
          }

          class ZodDate extends ZodType {
            constructor(def = {}) { super({typeName: 'ZodDate', coerce: false, ...def}); }
            _parse(input, path) {
              const d = this._def.coerce ? new Date(input) : input;
              return (d instanceof Date && !Number.isNaN(d.getTime())) ? ok(d) : fail(path, 'Expected valid Date', 'invalid_date');
            }
          }

          class ZodNull extends ZodType {
            _parse(input, path) { return input === null ? ok(null) : fail(path, 'Expected null', 'invalid_type'); }
          }

          class ZodUndefined extends ZodType {
            _parse(input, path) { return input === undefined ? ok(undefined) : fail(path, 'Expected undefined', 'invalid_type'); }
          }

          class ZodVoid extends ZodType {
            _parse(input, path) { return input === undefined ? ok(undefined) : fail(path, 'Expected void', 'invalid_type'); }
          }

          class ZodNever extends ZodType {
            _parse(input, path) { return fail(path, 'Expected never', 'invalid_type'); }
          }

          class ZodAny extends ZodType {
            _parse(input) { return ok(input); }
          }

          class ZodUnknown extends ZodType {
            _parse(input) { return ok(input); }
          }

          class ZodLiteral extends ZodType {
            constructor(value) { super({typeName: 'ZodLiteral', value}); this.value = value; }
            _parse(input, path) {
              return Object.is(input, this.value) ? ok(input) : fail(path, 'Expected literal ' + JSON.stringify(this.value), 'invalid_literal');
            }
          }

          class ZodEnum extends ZodType {
            constructor(values) {
              super({typeName: 'ZodEnum', values: Array.from(values)});
              this.options = this._def.values;
              this.enum = Object.fromEntries(this.options.map(v => [v, v]));
            }
            exclude(list) { const drop = new Set(list); return new ZodEnum(this.options.filter(v => !drop.has(v))); }
            extract(list) { const keep = new Set(list); return new ZodEnum(this.options.filter(v => keep.has(v))); }
            _parse(input, path) {
              return this.options.includes(input)
                ? ok(input)
                : fail(path, 'Invalid enum value. Expected ' + this.options.join(' | '), 'invalid_enum_value');
            }
          }

          class ZodNativeEnum extends ZodType {
            constructor(enumObj) {
              super({typeName: 'ZodNativeEnum', enumObj});
              const vals = [];
              for (const [k, v] of Object.entries(enumObj || {})) {
                if (typeof enumObj[v] !== 'number') vals.push(v);
              }
              this._values = vals;
            }
            _parse(input, path) {
              return this._values.includes(input) ? ok(input) : fail(path, 'Invalid native enum value', 'invalid_enum_value');
            }
          }

          class ZodArray extends ZodType {
            constructor(element, def = {}) {
              super({typeName: 'ZodArray', element, checks: [], ...def});
              this.element = element;
            }
            _clone(extraDef = {}) {
              const next = super._clone(extraDef);
              next.element = next._def.element;
              return next;
            }
            _addCheck(c) { return this._clone({checks: this._def.checks.concat([c])}); }
            min(n, msg) { return this._addCheck({kind: 'min', value: n, message: msg || ('Array must contain at least ' + n + ' element(s)')}); }
            max(n, msg) { return this._addCheck({kind: 'max', value: n, message: msg || ('Array must contain at most ' + n + ' element(s)')}); }
            length(n, msg) { return this._addCheck({kind: 'length', value: n, message: msg || ('Array must contain exactly ' + n + ' element(s)')}); }
            nonempty(msg) { return this.min(1, msg || 'Array must not be empty'); }
            _parse(input, path) {
              if (!Array.isArray(input)) return fail(path, 'Expected array', 'invalid_type');
              const issues = [];
              for (const c of this._def.checks) {
                if (c.kind === 'min' && input.length < c.value) issues.push({code: 'too_small', path: path.slice(), message: c.message});
                else if (c.kind === 'max' && input.length > c.value) issues.push({code: 'too_big', path: path.slice(), message: c.message});
                else if (c.kind === 'length' && input.length !== c.value) issues.push({code: 'too_small', path: path.slice(), message: c.message});
              }
              const out = [];
              for (let i = 0; i < input.length; i++) {
                const res = this.element._parse(input[i], path.concat([i]));
                if (res.ok) out.push(res.value);
                else issues.push(...res.issues);
              }
              return issues.length ? failMany(issues) : ok(out);
            }
          }

          class ZodTuple extends ZodType {
            constructor(items, rest = null) { super({typeName: 'ZodTuple', items, rest}); this._items = items; this._rest = rest; }
            rest(schema) { return new ZodTuple(this._items, schema); }
            _parse(input, path) {
              if (!Array.isArray(input)) return fail(path, 'Expected tuple array', 'invalid_type');
              if (input.length < this._items.length) return fail(path, 'Tuple must contain at least ' + this._items.length + ' element(s)', 'too_small');
              if (!this._rest && input.length > this._items.length) return fail(path, 'Tuple must contain at most ' + this._items.length + ' element(s)', 'too_big');
              const issues = [];
              const out = [];
              for (let i = 0; i < input.length; i++) {
                const schema = i < this._items.length ? this._items[i] : this._rest;
                const res = schema._parse(input[i], path.concat([i]));
                if (res.ok) out.push(res.value);
                else issues.push(...res.issues);
              }
              return issues.length ? failMany(issues) : ok(out);
            }
          }

          class ZodRecord extends ZodType {
            constructor(keySchema, valueSchema) {
              super({typeName: 'ZodRecord', keySchema, valueSchema});
              this._keySchema = keySchema;
              this._valueSchema = valueSchema;
            }
            _parse(input, path) {
              if (!input || typeof input !== 'object' || Array.isArray(input)) return fail(path, 'Expected object record', 'invalid_type');
              const issues = [];
              const out = {};
              for (const [k, v] of Object.entries(input)) {
                if (this._keySchema) {
                  const kr = this._keySchema._parse(k, path.concat([k]));
                  if (!kr.ok) { issues.push(...kr.issues); continue; }
                }
                const vr = this._valueSchema._parse(v, path.concat([k]));
                if (vr.ok) out[k] = vr.value;
                else issues.push(...vr.issues);
              }
              return issues.length ? failMany(issues) : ok(out);
            }
          }

          class ZodObject extends ZodType {
            constructor(shape = {}, def = {}) {
              super({typeName: 'ZodObject', shape: {...shape}, unknownKeys: 'strip', catchall: null, ...def});
              this.shape = this._def.shape;
            }
            _clone(extraDef = {}) {
              const next = super._clone(extraDef);
              next.shape = next._def.shape;
              return next;
            }
            passthrough() { return this._clone({unknownKeys: 'passthrough'}); }
            loose() { return this.passthrough(); }
            strict() { return this._clone({unknownKeys: 'strict'}); }
            strip() { return this._clone({unknownKeys: 'strip'}); }
            catchall(schema) { return this._clone({catchall: schema}); }
            extend(extra) { return this._clone({shape: {...this.shape, ...extra}}); }
            merge(other) { return this.extend(other && other.shape ? other.shape : {}); }
            pick(mask) {
              const next = {};
              for (const k of Object.keys(mask || {})) { if (mask[k] && k in this.shape) next[k] = this.shape[k]; }
              return this._clone({shape: next});
            }
            omit(mask) {
              const next = {};
              for (const k of Object.keys(this.shape)) { if (!(mask && mask[k])) next[k] = this.shape[k]; }
              return this._clone({shape: next});
            }
            partial(mask) {
              const next = {};
              for (const [k, v] of Object.entries(this.shape)) {
                next[k] = (!mask || mask[k]) ? v.optional() : v;
              }
              return this._clone({shape: next});
            }
            deepPartial() {
              const next = {};
              for (const [k, v] of Object.entries(this.shape)) {
                next[k] = (v instanceof ZodObject ? v.deepPartial() : v).optional();
              }
              return this._clone({shape: next});
            }
            required(mask) {
              const next = {};
              for (const [k, v] of Object.entries(this.shape)) {
                next[k] = ((!mask || mask[k]) && v instanceof ZodOptional) ? v.unwrap() : v;
              }
              return this._clone({shape: next});
            }
            keyof() { return new ZodEnum(Object.keys(this.shape)); }
            _parse(input, path) {
              if (!input || typeof input !== 'object' || Array.isArray(input)) {
                return fail(path, 'Expected object, received ' + (input === null ? 'null' : (Array.isArray(input) ? 'array' : typeof input)), 'invalid_type');
              }
              const issues = [];
              const out = {};
              const shape = this.shape;
              for (const [k, schema] of Object.entries(shape)) {
                const res = schema._parse(input[k], path.concat([k]));
                if (res.ok) {
                  if (res.value !== undefined || k in input) out[k] = res.value;
                } else {
                  issues.push(...res.issues);
                }
              }
              const extraKeys = Object.keys(input).filter(k => !(k in shape));
              if (this._def.catchall) {
                for (const k of extraKeys) {
                  const res = this._def.catchall._parse(input[k], path.concat([k]));
                  if (res.ok) out[k] = res.value;
                  else issues.push(...res.issues);
                }
              } else if (this._def.unknownKeys === 'passthrough') {
                for (const k of extraKeys) out[k] = input[k];
              } else if (this._def.unknownKeys === 'strict' && extraKeys.length > 0) {
                issues.push({code: 'unrecognized_keys', path: path.slice(), keys: extraKeys, message: 'Unrecognized key(s) in object: ' + extraKeys.join(', ')});
              }
              return issues.length ? failMany(issues) : ok(out);
            }
          }

          class ZodUnion extends ZodType {
            constructor(options) { super({typeName: 'ZodUnion', options}); this.options = options; }
            _parse(input, path) {
              const unionIssues = [];
              for (const opt of this.options) {
                const res = opt._parse(input, path);
                if (res.ok) return res;
                unionIssues.push(...res.issues);
              }
              return fail(path, 'Invalid input for union', 'invalid_union', {unionErrors: unionIssues});
            }
          }

          class ZodDiscriminatedUnion extends ZodType {
            constructor(discriminator, options) {
              super({typeName: 'ZodDiscriminatedUnion', discriminator, options});
              this.discriminator = discriminator;
              this.options = options;
            }
            _parse(input, path) {
              if (!input || typeof input !== 'object') return fail(path, 'Expected object', 'invalid_type');
              const tag = input[this.discriminator];
              for (const opt of this.options) {
                const lit = opt.shape && opt.shape[this.discriminator];
                if (lit instanceof ZodLiteral && Object.is(lit.value, tag)) {
                  return opt._parse(input, path);
                }
              }
              return fail(path.concat([this.discriminator]), 'Invalid discriminator value', 'invalid_union_discriminator');
            }
          }

          class ZodIntersection extends ZodType {
            constructor(left, right) { super({typeName: 'ZodIntersection'}); this._left = left; this._right = right; }
            _parse(input, path) {
              const l = this._left._parse(input, path);
              if (!l.ok) return l;
              const r = this._right._parse(input, path);
              if (!r.ok) return r;
              if (l.value && r.value && typeof l.value === 'object' && typeof r.value === 'object' && !Array.isArray(l.value) && !Array.isArray(r.value)) {
                return ok({...l.value, ...r.value});
              }
              return ok(r.value);
            }
          }

          const z = {
            ZodError,
            ZodType,
            object: shape => new ZodObject(shape),
            strictObject: shape => new ZodObject(shape).strict(),
            looseObject: shape => new ZodObject(shape).passthrough(),
            string: () => new ZodString(),
            number: () => new ZodNumber(),
            boolean: () => new ZodBoolean(),
            bigint: () => new ZodBigInt(),
            date: () => new ZodDate(),
            array: element => new ZodArray(element),
            record: (first, second) => second ? new ZodRecord(first, second) : new ZodRecord(null, first),
            enum: values => new ZodEnum(values),
            nativeEnum: obj => new ZodNativeEnum(obj),
            literal: value => new ZodLiteral(value),
            union: options => new ZodUnion(options),
            discriminatedUnion: (disc, options) => new ZodDiscriminatedUnion(disc, options),
            intersection: (left, right) => new ZodIntersection(left, right),
            tuple: items => new ZodTuple(items),
            any: () => new ZodAny(),
            unknown: () => new ZodUnknown(),
            null: () => new ZodNull(),
            undefined: () => new ZodUndefined(),
            void: () => new ZodVoid(),
            never: () => new ZodNever(),
            custom: (check, msg) => new ZodAny().refine(check || (() => true), msg || 'Invalid custom value'),
            instanceof: (cls, msg) => new ZodAny().refine(v => v instanceof cls, msg || 'Invalid instance'),
            preprocess: (fn, schema) => new ZodAny().transform(fn).pipe(schema),
            coerce: {
              string: () => new ZodString({coerce: true}),
              number: () => new ZodNumber({coerce: true}),
              boolean: () => new ZodBoolean({coerce: true}),
              bigint: () => new ZodBigInt({coerce: true}),
              date: () => new ZodDate({coerce: true}),
            },
          };

          globalObj.z = z;
          globalObj.zod = z;
          globalObj.Zod = {z, ZodError};
          if (typeof window !== 'undefined') {
            window.z = z;
            window.zod = z;
            window.Zod = globalObj.Zod;
          }
        })(typeof globalThis !== 'undefined' ? globalThis : window);
    """.trimIndent()

    fun buildJQueryScript(): String = """
        (function installStminiJQuery(globalObj) {
          'use strict';

          const eventStore = new WeakMap();
          const dataStore = new WeakMap();
          const hiddenDisplayStore = new WeakMap();

          const toCamel = s => String(s).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
          const toKebab = s => String(s).replace(/([A-Z])/g, '-$1').toLowerCase();
          const isHtmlString = s => typeof s === 'string' && s.trim().startsWith('<') && s.trim().endsWith('>') && s.trim().length >= 3;

          function parseHtml(html) {
            if (typeof document === 'undefined') return [];
            const tpl = document.createElement('template');
            tpl.innerHTML = String(html).trim();
            return Array.from(tpl.content.childNodes).filter(n => n.nodeType === 1 || (n.nodeType === 3 && n.textContent.trim()));
          }

          function uniqueNodes(list) {
            const seen = new Set();
            const out = [];
            for (const item of list) {
              if (item && !seen.has(item)) { seen.add(item); out.push(item); }
            }
            return out;
          }

          function parseDataValue(raw) {
            if (raw === 'true') return true;
            if (raw === 'false') return false;
            if (raw === 'null') return null;
            if (raw !== '' && !Number.isNaN(Number(raw)) && String(Number(raw)) === raw) return Number(raw);
            if ((raw.startsWith('{') && raw.endsWith('}')) || (raw.startsWith('[') && raw.endsWith(']'))) {
              try { return JSON.parse(raw); } catch (_) {}
            }
            return raw;
          }

          function toNodeList(arg) {
            if (arg == null) return [];
            if (arg instanceof JQueryCollection) return Array.from(arg);
            if (typeof arg === 'string') return parseHtml(arg);
            if (Array.isArray(arg)) return arg.flatMap(toNodeList);
            if (typeof Node !== 'undefined' && arg instanceof Node) return [arg];
            return [];
          }

          function insertItems(targets, args, position) {
            for (let tIdx = 0; tIdx < targets.length; tIdx++) {
              const target = targets[tIdx];
              if (!target || target.nodeType !== 1) continue;
              const items = position === 'afterbegin' ? args.slice().reverse() : args;
              for (const raw of items) {
                const resolved = typeof raw === 'function' ? raw.call(target, tIdx, target.innerHTML) : raw;
                if (resolved == null) continue;
                if (typeof resolved === 'string') {
                  if (isHtmlString(resolved)) {
                    target.insertAdjacentHTML(position, resolved);
                  } else {
                    const textNode = document.createTextNode(resolved);
                    if (position === 'beforeend') target.appendChild(textNode);
                    else if (position === 'afterbegin') target.insertBefore(textNode, target.firstChild);
                    else if (position === 'beforebegin' && target.parentNode) target.parentNode.insertBefore(textNode, target);
                    else if (position === 'afterend' && target.parentNode) target.parentNode.insertBefore(textNode, target.nextSibling);
                  }
                } else {
                  const nodes = toNodeList(resolved);
                  const ordered = position === 'afterbegin' ? nodes.slice().reverse() : nodes;
                  for (const node of ordered) {
                    const ins = tIdx === 0 ? node : node.cloneNode(true);
                    if (position === 'beforeend') target.appendChild(ins);
                    else if (position === 'afterbegin') target.insertBefore(ins, target.firstChild);
                    else if (position === 'beforebegin' && target.parentNode) target.parentNode.insertBefore(ins, target);
                    else if (position === 'afterend' && target.parentNode) target.parentNode.insertBefore(ins, target.nextSibling);
                  }
                }
              }
            }
          }

          function splitEventSpec(spec) {
            const parts = String(spec).split('.');
            return {type: parts[0], ns: parts.slice(1).filter(Boolean)};
          }

          function JQueryCollection(nodes) {
            const list = uniqueNodes(nodes);
            this.length = list.length;
            for (let i = 0; i < list.length; i++) this[i] = list[i];
          }

          const fn = JQueryCollection.prototype;
          fn.jquery = '3.7.1-stmini';
          fn[Symbol.iterator] = function* () {
            for (let i = 0; i < this.length; i++) yield this[i];
          };
          fn.toArray = function() { return Array.from(this); };
          fn.get = function(index) {
            if (index === undefined) return this.toArray();
            return index < 0 ? this[this.length + index] : this[index];
          };
          fn.eq = function(index) {
            const idx = index < 0 ? this.length + index : index;
            return new JQueryCollection(idx >= 0 && idx < this.length ? [this[idx]] : []);
          };
          fn.first = function() { return this.eq(0); };
          fn.last = function() { return this.eq(-1); };
          fn.each = function(callback) {
            for (let i = 0; i < this.length; i++) {
              if (callback.call(this[i], i, this[i]) === false) break;
            }
            return this;
          };
          fn.map = function(callback) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const res = callback.call(this[i], i, this[i]);
              if (res != null) {
                if (Array.isArray(res)) out.push(...res);
                else out.push(res);
              }
            }
            return new JQueryCollection(out);
          };
          fn.filter = function(selectorOrFn) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (typeof selectorOrFn === 'function') {
                if (selectorOrFn.call(el, i, el)) out.push(el);
              } else if (el && el.matches && el.matches(selectorOrFn)) {
                out.push(el);
              }
            }
            return new JQueryCollection(out);
          };
          fn.not = function(selectorOrFn) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (typeof selectorOrFn === 'function') {
                if (!selectorOrFn.call(el, i, el)) out.push(el);
              } else if (!el || !el.matches || !el.matches(selectorOrFn)) {
                out.push(el);
              }
            }
            return new JQueryCollection(out);
          };
          fn.is = function(selectorOrFn) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (typeof selectorOrFn === 'function') { if (selectorOrFn.call(el, i, el)) return true; }
              else if (el && el.matches && el.matches(selectorOrFn)) return true;
            }
            return false;
          };
          fn.find = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (el && typeof el.querySelectorAll === 'function') {
                out.push(...el.querySelectorAll(selector));
              }
            }
            return new JQueryCollection(out);
          };
          fn.children = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.children) continue;
              for (const child of el.children) {
                if (!selector || (child.matches && child.matches(selector))) out.push(child);
              }
            }
            return new JQueryCollection(out);
          };
          fn.parent = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const p = this[i] && this[i].parentElement;
              if (p && (!selector || (p.matches && p.matches(selector)))) out.push(p);
            }
            return new JQueryCollection(out);
          };
          fn.parents = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              let p = this[i] && this[i].parentElement;
              while (p) {
                if (!selector || (p.matches && p.matches(selector))) out.push(p);
                p = p.parentElement;
              }
            }
            return new JQueryCollection(out);
          };
          fn.closest = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (el && typeof el.closest === 'function') {
                const found = el.closest(selector);
                if (found) out.push(found);
              }
            }
            return new JQueryCollection(out);
          };
          fn.siblings = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              const parent = el && el.parentElement;
              if (!parent) continue;
              for (const child of parent.children) {
                if (child !== el && (!selector || (child.matches && child.matches(selector)))) out.push(child);
              }
            }
            return new JQueryCollection(out);
          };
          fn.next = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const n = this[i] && this[i].nextElementSibling;
              if (n && (!selector || (n.matches && n.matches(selector)))) out.push(n);
            }
            return new JQueryCollection(out);
          };
          fn.prev = function(selector) {
            const out = [];
            for (let i = 0; i < this.length; i++) {
              const p = this[i] && this[i].previousElementSibling;
              if (p && (!selector || (p.matches && p.matches(selector)))) out.push(p);
            }
            return new JQueryCollection(out);
          };
          fn.attr = function(name, value) {
            if (typeof name === 'object' && name !== null) {
              for (const [k, v] of Object.entries(name)) this.attr(k, v);
              return this;
            }
            if (value === undefined) {
              const el = this[0];
              if (!el || !el.getAttribute) return undefined;
              const v = el.getAttribute(name);
              return v === null ? undefined : v;
            }
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.setAttribute) continue;
              const resolved = typeof value === 'function' ? value.call(el, i, el.getAttribute(name)) : value;
              if (resolved === null) el.removeAttribute(name);
              else if (resolved !== undefined) el.setAttribute(name, String(resolved));
            }
            return this;
          };
          fn.removeAttr = function(names) {
            const list = String(names || '').trim().split(/\s+/).filter(Boolean);
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (el && el.removeAttribute) list.forEach(n => el.removeAttribute(n));
            }
            return this;
          };
          fn.prop = function(name, value) {
            if (typeof name === 'object' && name !== null) {
              for (const [k, v] of Object.entries(name)) this.prop(k, v);
              return this;
            }
            if (value === undefined) return this[0] ? this[0][name] : undefined;
            for (let i = 0; i < this.length; i++) {
              if (this[i]) this[i][name] = typeof value === 'function' ? value.call(this[i], i, this[i][name]) : value;
            }
            return this;
          };
          fn.data = function(key, value) {
            if (key === undefined) {
              const el = this[0];
              if (!el) return undefined;
              const out = {};
              if (el.dataset) {
                for (const [k, v] of Object.entries(el.dataset)) out[k] = parseDataValue(v);
              }
              const stored = dataStore.get(el);
              if (stored) Object.assign(out, stored);
              return out;
            }
            if (typeof key === 'object' && key !== null) {
              for (const [k, v] of Object.entries(key)) this.data(k, v);
              return this;
            }
            const camel = toCamel(key);
            if (value === undefined) {
              const el = this[0];
              if (!el) return undefined;
              const stored = dataStore.get(el);
              if (stored && camel in stored) return stored[camel];
              if (el.getAttribute) {
                const attr = el.getAttribute('data-' + toKebab(camel));
                if (attr !== null) return parseDataValue(attr);
              }
              return undefined;
            }
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el) continue;
              let stored = dataStore.get(el);
              if (!stored) { stored = {}; dataStore.set(el, stored); }
              stored[camel] = value;
            }
            return this;
          };
          fn.val = function(value) {
            if (value === undefined) {
              const el = this[0];
              if (!el) return undefined;
              if (el.tagName === 'SELECT' && el.multiple) {
                return Array.from(el.selectedOptions || []).map(o => o.value);
              }
              return el.value;
            }
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el) continue;
              const resolved = typeof value === 'function' ? value.call(el, i, el.value) : value;
              el.value = resolved == null ? '' : resolved;
            }
            return this;
          };
          fn.css = function(prop, value) {
            if (typeof prop === 'object' && prop !== null) {
              for (const [k, v] of Object.entries(prop)) this.css(k, v);
              return this;
            }
            const isCustom = typeof prop === 'string' && prop.startsWith('--');
            if (value === undefined) {
              const el = this[0];
              if (!el) return undefined;
              if (isCustom) {
                const inlineVal = el.style && el.style.getPropertyValue(prop);
                if (inlineVal) return inlineVal.trim();
                return typeof getComputedStyle === 'function' ? getComputedStyle(el).getPropertyValue(prop).trim() : '';
              }
              const kebab = toKebab(prop);
              if (typeof getComputedStyle === 'function') {
                const computed = getComputedStyle(el).getPropertyValue(kebab);
                if (computed) return computed;
              }
              return el.style ? el.style[toCamel(prop)] : '';
            }
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.style) continue;
              const resolved = typeof value === 'function' ? value.call(el, i, el.style[toCamel(prop)]) : value;
              if (isCustom) {
                if (resolved === '' || resolved === null) el.style.removeProperty(prop);
                else el.style.setProperty(prop, String(resolved));
              } else {
                const unitless = /^(opacity|zIndex|fontWeight|lineHeight|flex|flexGrow|flexShrink|order|zoom|columns|columnCount)$/;
                const camel = toCamel(prop);
                const finalVal = (typeof resolved === 'number' && !unitless.test(camel)) ? resolved + 'px' : String(resolved ?? '');
                el.style[camel] = finalVal;
              }
            }
            return this;
          };
          fn.addClass = function(classes) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.classList) continue;
              const raw = typeof classes === 'function' ? classes.call(el, i, el.className) : classes;
              String(raw || '').trim().split(/\s+/).filter(Boolean).forEach(c => el.classList.add(c));
            }
            return this;
          };
          fn.removeClass = function(classes) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.classList) continue;
              if (classes === undefined) { el.className = ''; continue; }
              const raw = typeof classes === 'function' ? classes.call(el, i, el.className) : classes;
              String(raw || '').trim().split(/\s+/).filter(Boolean).forEach(c => el.classList.remove(c));
            }
            return this;
          };
          fn.toggleClass = function(classes, force) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.classList) continue;
              const raw = typeof classes === 'function' ? classes.call(el, i, el.className, force) : classes;
              String(raw || '').trim().split(/\s+/).filter(Boolean).forEach(c => {
                if (force === undefined) el.classList.toggle(c);
                else el.classList.toggle(c, Boolean(force));
              });
            }
            return this;
          };
          fn.hasClass = function(className) {
            for (let i = 0; i < this.length; i++) {
              if (this[i] && this[i].classList && this[i].classList.contains(className)) return true;
            }
            return false;
          };
          fn.hide = function() {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.style) continue;
              if (el.style.display !== 'none') {
                if (el.style.display) hiddenDisplayStore.set(el, el.style.display);
                el.style.display = 'none';
              }
            }
            return this;
          };
          fn.show = function() {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.style) continue;
              if (el.style.display === 'none') {
                el.style.display = hiddenDisplayStore.get(el) || '';
              }
            }
            return this;
          };
          fn.toggle = function(force) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || !el.style) continue;
              const isHidden = el.style.display === 'none' || (typeof getComputedStyle === 'function' && getComputedStyle(el).display === 'none');
              const shouldShow = force === undefined ? isHidden : Boolean(force);
              if (shouldShow) $(el).show();
              else $(el).hide();
            }
            return this;
          };
          fn.html = function(value) {
            if (value === undefined) return this[0] ? this[0].innerHTML : undefined;
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el) continue;
              const resolved = typeof value === 'function' ? value.call(el, i, el.innerHTML) : value;
              el.innerHTML = resolved == null ? '' : String(resolved);
            }
            return this;
          };
          fn.text = function(value) {
            if (value === undefined) return this[0] ? this[0].textContent : '';
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el) continue;
              const resolved = typeof value === 'function' ? value.call(el, i, el.textContent) : value;
              el.textContent = resolved == null ? '' : String(resolved);
            }
            return this;
          };
          fn.empty = function() {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (el) el.innerHTML = '';
            }
            return this;
          };
          fn.remove = function(selector) {
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el) continue;
              if (!selector || (el.matches && el.matches(selector))) {
                if (el.remove) el.remove();
                else if (el.parentNode) el.parentNode.removeChild(el);
              }
            }
            return this;
          };
          fn.detach = fn.remove;
          fn.append = function(...args) { insertItems(this, args, 'beforeend'); return this; };
          fn.prepend = function(...args) { insertItems(this, args, 'afterbegin'); return this; };
          fn.before = function(...args) { insertItems(this, args, 'beforebegin'); return this; };
          fn.after = function(...args) { insertItems(this, args, 'afterend'); return this; };
          fn.appendTo = function(target) { $(target).append(this); return this; };
          fn.prependTo = function(target) { $(target).prepend(this); return this; };
          fn.clone = function() {
            return new JQueryCollection(this.toArray().map(n => n && n.cloneNode ? n.cloneNode(true) : n));
          };
          fn.on = function(events, selector, handler) {
            let sel = null;
            let fnHandler = handler;
            if (typeof selector === 'function') {
              fnHandler = selector;
            } else {
              sel = selector;
            }
            if (typeof fnHandler !== 'function') return this;
            const specs = String(events || '').trim().split(/\s+/).filter(Boolean).map(splitEventSpec);
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || typeof el.addEventListener !== 'function') continue;
              let records = eventStore.get(el);
              if (!records) { records = []; eventStore.set(el, records); }
              for (const spec of specs) {
                if (!spec.type) continue;
                const wrapped = sel
                  ? function(e) {
                      const target = e.target && typeof e.target.closest === 'function' ? e.target.closest(sel) : null;
                      if (target && (el === target || (el.contains && el.contains(target)))) {
                        return fnHandler.call(target, e, ...(Array.isArray(e.detail) ? e.detail : (e.detail !== undefined ? [e.detail] : [])));
                      }
                    }
                  : function(e) {
                      return fnHandler.call(el, e, ...(Array.isArray(e.detail) ? e.detail : (e.detail !== undefined ? [e.detail] : [])));
                    };
                el.addEventListener(spec.type, wrapped);
                records.push({type: spec.type, ns: spec.ns, selector: sel, handler: fnHandler, wrapped});
              }
            }
            return this;
          };
          fn.one = function(events, selector, handler) {
            let sel = null;
            let fnHandler = handler;
            if (typeof selector === 'function') fnHandler = selector;
            else sel = selector;
            if (typeof fnHandler !== 'function') return this;
            const self = this;
            const onceWrapper = function(...args) {
              self.off(events, sel || undefined, onceWrapper);
              return fnHandler.apply(this, args);
            };
            return sel ? this.on(events, sel, onceWrapper) : this.on(events, onceWrapper);
          };
          fn.off = function(events, selector, handler) {
            let sel = null;
            let fnHandler = handler;
            if (typeof selector === 'function') fnHandler = selector;
            else if (typeof selector === 'string') sel = selector;
            const specs = events ? String(events).trim().split(/\s+/).filter(Boolean).map(splitEventSpec) : null;
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              const records = el && eventStore.get(el);
              if (!records || records.length === 0) continue;
              const remaining = [];
              for (const rec of records) {
                const matchesSpec = !specs || specs.some(s =>
                  (!s.type || s.type === rec.type) &&
                  (s.ns.length === 0 || s.ns.every(ns => rec.ns.includes(ns)))
                );
                const matchesSel = !sel || rec.selector === sel;
                const matchesHandler = !fnHandler || rec.handler === fnHandler;
                if (matchesSpec && matchesSel && matchesHandler) {
                  el.removeEventListener(rec.type, rec.wrapped);
                } else {
                  remaining.push(rec);
                }
              }
              eventStore.set(el, remaining);
            }
            return this;
          };
          fn.trigger = function(event, extraData) {
            const evtName = typeof event === 'string' ? event : (event && event.type);
            if (!evtName) return this;
            for (let i = 0; i < this.length; i++) {
              const el = this[i];
              if (!el || typeof el.dispatchEvent !== 'function') continue;
              const ev = typeof CustomEvent === 'function'
                ? new CustomEvent(evtName, {bubbles: true, cancelable: true, detail: extraData})
                : new Event(evtName, {bubbles: true, cancelable: true});
              el.dispatchEvent(ev);
            }
            return this;
          };
          for (const evName of ['click', 'change', 'input', 'submit', 'focus', 'blur', 'keydown', 'keyup', 'mouseenter', 'mouseleave']) {
            fn[evName] = function(handler) {
              return handler === undefined ? this.trigger(evName) : this.on(evName, handler);
            };
          }
          fn.load = function(url, cb) {
            const nodes = this.toArray();
            return fetch(url).then(r => r.text()).then(async text => {
              for (const node of nodes) {
                node.innerHTML = text;
                if (!globalObj.Vue) {
                  try {
                    const vueCode = await fetch('https://cdn.jsdelivr.net/npm/vue@2.7.16/dist/vue.min.js').then(r => r.text());
                    (0, eval)(vueCode);
                  } catch (e) { console.error('Vue preload failed', e); }
                }
                for (const s of Array.from(node.querySelectorAll('script'))) {
                  if (s.src) { const code = await fetch(s.src).then(r => r.text()); (0, eval)(code); }
                  else if (s.type === 'module') { await import(URL.createObjectURL(new Blob([s.textContent], {type: 'text/javascript'}))); }
                  else { try { (0, eval)(s.textContent); } catch (e) { console.error(e); } }
                }
                if (typeof cb === 'function') cb.call(node, text, 'success', null);
              }
              return text;
            });
          };

          function $(selector, context) {
            if (typeof selector === 'function') {
              if (typeof document === 'undefined' || document.readyState !== 'loading') {
                selector($);
              } else {
                document.addEventListener('DOMContentLoaded', () => selector($), {once: true});
              }
              return new JQueryCollection(typeof document !== 'undefined' ? [document] : []);
            }
            if (!selector) return new JQueryCollection([]);
            if (selector instanceof JQueryCollection) return selector;
            if (typeof selector === 'string') {
              if (isHtmlString(selector)) return new JQueryCollection(parseHtml(selector));
              const root = context instanceof JQueryCollection ? context[0] : (context || (typeof document !== 'undefined' ? document : null));
              if (!root || typeof root.querySelectorAll !== 'function') return new JQueryCollection([]);
              return new JQueryCollection(Array.from(root.querySelectorAll(selector)));
            }
            if (typeof selector.length === 'number' && selector !== globalObj && selector.nodeType === undefined && typeof selector !== 'function') {
              return new JQueryCollection(Array.from(selector));
            }
            return new JQueryCollection([selector]);
          }

          $.fn = fn;
          $.prototype = fn;
          $.isArray = Array.isArray;
          $.isFunction = v => typeof v === 'function';
          const objCtorStr = Function.prototype.toString.call(Object);
          $.isPlainObject = v => {
            if (v == null || typeof v !== 'object') return false;
            const proto = Object.getPrototypeOf(v);
            if (!proto) return true;
            const ctor = Object.prototype.hasOwnProperty.call(proto, 'constructor') && proto.constructor;
            return typeof ctor === 'function' && Function.prototype.toString.call(ctor) === objCtorStr;
          };
          $.trim = s => (s == null ? '' : String(s).trim());
          $.noop = () => {};
          $.parseHTML = parseHtml;

          $.each = function(collection, callback) {
            if (!collection || typeof callback !== 'function') return collection;
            if (Array.isArray(collection) || typeof collection.length === 'number') {
              for (let i = 0; i < collection.length; i++) {
                if (callback.call(collection[i], i, collection[i]) === false) break;
              }
            } else {
              for (const k of Object.keys(collection)) {
                if (callback.call(collection[k], k, collection[k]) === false) break;
              }
            }
            return collection;
          };

          $.map = function(collection, callback) {
            const out = [];
            if (!collection || typeof callback !== 'function') return out;
            if (Array.isArray(collection) || typeof collection.length === 'number') {
              for (let i = 0; i < collection.length; i++) {
                const res = callback(collection[i], i);
                if (res != null) { if (Array.isArray(res)) out.push(...res); else out.push(res); }
              }
            } else {
              for (const k of Object.keys(collection)) {
                const res = callback(collection[k], k);
                if (res != null) { if (Array.isArray(res)) out.push(...res); else out.push(res); }
              }
            }
            return out;
          };

          $.extend = function(...args) {
            let deep = false;
            let i = 0;
            if (typeof args[0] === 'boolean') { deep = args[0]; i = 1; }
            let target = args[i] || {};
            if (typeof target !== 'object' && typeof target !== 'function') target = {};
            i++;
            for (; i < args.length; i++) {
              const src = args[i];
              if (src == null) continue;
              for (const key of Object.keys(src)) {
                if (key === '__proto__' || key === 'constructor' || key === 'prototype') continue;
                const val = src[key];
                if (val === undefined || val === target) continue;
                if (deep && (Array.isArray(val) || $.isPlainObject(val))) {
                  const base = Array.isArray(val)
                    ? (Array.isArray(target[key]) ? target[key] : [])
                    : ($.isPlainObject(target[key]) ? target[key] : {});
                  target[key] = $.extend(true, base, val);
                } else {
                  target[key] = val;
                }
              }
            }
            return target;
          };

          function decorateDeferred(promise) {
            promise.done = cb => { promise.then(cb, () => {}); return promise; };
            promise.fail = cb => { promise.then(() => {}, cb); return promise; };
            promise.always = cb => { promise.then(cb, cb); return promise; };
            return promise;
          }

          $.ajax = function(urlOrOpts, maybeOpts) {
            const opts = typeof urlOrOpts === 'string'
              ? Object.assign({}, maybeOpts || {}, {url: urlOrOpts})
              : Object.assign({}, urlOrOpts || {});
            let url = String(opts.url || '');
            const method = String(opts.method || opts.type || 'GET').toUpperCase();
            const headers = Object.assign({}, opts.headers || {});
            const fetchInit = {method, headers};

            if (opts.data != null) {
              if (method === 'GET' || method === 'HEAD') {
                const qs = typeof opts.data === 'string'
                  ? opts.data
                  : new URLSearchParams(opts.data).toString();
                if (qs) url += (url.includes('?') ? '&' : '?') + qs;
              } else if (typeof opts.data === 'string') {
                fetchInit.body = opts.data;
                if (opts.contentType && opts.contentType !== false) headers['Content-Type'] = opts.contentType;
              } else {
                const ct = opts.contentType === undefined ? 'application/x-www-form-urlencoded; charset=UTF-8' : opts.contentType;
                if (ct && String(ct).includes('json')) {
                  fetchInit.body = JSON.stringify(opts.data);
                } else {
                  fetchInit.body = new URLSearchParams(opts.data).toString();
                }
                if (ct && ct !== false) headers['Content-Type'] = ct;
              }
            }

            const p = fetch(url, fetchInit).then(async resp => {
              const rawText = await resp.text();
              if (!resp.ok) {
                const err = new Error('HTTP ' + resp.status + ' ' + resp.statusText);
                err.status = resp.status;
                err.responseText = rawText;
                if (typeof opts.error === 'function') opts.error(resp, 'error', err);
                if (typeof opts.complete === 'function') opts.complete(resp, 'error');
                throw err;
              }
              let parsed = rawText;
              const dt = opts.dataType ? String(opts.dataType).toLowerCase() : '';
              const respCt = resp.headers && resp.headers.get ? (resp.headers.get('content-type') || '') : '';
              if (dt === 'json' || (!dt && respCt.includes('application/json'))) {
                try { parsed = JSON.parse(rawText); } catch (_) {}
              }
              if (typeof opts.success === 'function') opts.success(parsed, 'success', resp);
              if (typeof opts.complete === 'function') opts.complete(resp, 'success');
              return parsed;
            }, err => {
              if (typeof opts.error === 'function') opts.error(null, 'error', err);
              if (typeof opts.complete === 'function') opts.complete(null, 'error');
              throw err;
            });
            return decorateDeferred(p);
          };

          $.get = function(url, data, cb, dataType) {
            if (typeof data === 'function') { dataType = cb; cb = data; data = undefined; }
            return $.ajax({url, method: 'GET', data, success: cb, dataType});
          };
          $.post = function(url, data, cb, dataType) {
            if (typeof data === 'function') { dataType = cb; cb = data; data = undefined; }
            return $.ajax({url, method: 'POST', data, success: cb, dataType});
          };
          $.getJSON = function(url, data, cb) {
            if (typeof data === 'function') { cb = data; data = undefined; }
            return $.ajax({url, method: 'GET', data, success: cb, dataType: 'json'});
          };

          globalObj.$ = globalObj.jQuery = $;
          if (typeof window !== 'undefined') {
            window.$ = window.jQuery = $;
          }
        })(typeof globalThis !== 'undefined' ? globalThis : window);
    """.trimIndent()
}
