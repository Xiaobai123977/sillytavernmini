# STscript upstream command classification matrix

Source reviewed at `sillytavern/public/scripts/slash-commands.js` and its `slash-commands/` implementation directory. The main registration file contains 101 top-level registration sites and 101 distinct command names. Nested named arguments are excluded. Extension-provided commands and commands registered by imported modules are outside this count and require a later extension-specific inventory.

Batch 2.1 implements the pure execution commands 1:1. Runtime-backed operations remain explicit facade calls. Browser-facing commands return a structured `CapabilityUnsupportedError` until the Android host exposes an equivalent capability.

## Pure script, control-flow, and value commands

| Commands | Count | Batch 2.1 contract |
|---|---:|---|
| `echo`, `run`, `pass`, `delay`, `fuzzy`, `trimtokens`, `trimstart`, `trimend`, `upper`, `lower`, `substr`, `replace`, `test`, `match`, `array-wrap`, `array-unwrap` | 16 | Parse and evaluate locally, with bounded execution and deterministic values. `run` executes a named script-tree node within the current runtime. |
| `prompt-post-processing` | 1 | Deterministic transformation over an explicitly supplied prompt value. |
| `?` | 1 | Help metadata lookup from the frozen command registry. |

## Facade or runtime-backed commands

| Commands | Count | Required host contract |
|---|---:|---|
| `api`, `api-url`, `impersonate`, `instruct`, `instruct-on`, `instruct-off`, `instruct-state`, `context`, `char-find`, `char-create`, `char-update`, `char-duplicate`, `char-get`, `char-delete`, `rename-char` | 15 | Provider configuration, settings/context, and character/resource facades with optimistic revisions. |
| `delchat`, `renamechat`, `getchatname`, `closechat`, `tempchat`, `forcesave`, `chat-manager` | 7 | Chat facade operations and session lifecycle. UI-only sub-actions still require capability checks. |
| `message-role`, `message-name`, `sendas`, `sys`, `sysname`, `comment`, `single`, `bubble`, `flat`, `continue`, `regenerate`, `swipe`, `go`, `sysgen`, `ask`, `delname`, `send`, `trigger`, `hide`, `unhide`, `member-get`, `member-disable`, `member-enable`, `member-add`, `member-remove`, `member-up`, `member-down`, `member-peek`, `member-count`, `delswipe`, `addswipe`, `reroll-pick` | 32 | Message index resolution, chat generation and swipe contracts, world/trigger hooks, and group/member operations. Message-index negatives address the complete persisted array. |
| `messages`, `tokens`, `model`, `gen`, `genraw`, `stop`, `abort`, `inject`, `listinjects`, `flushinject`, `getpromptentry`, `setpromptentry`, `pm-render`, `tokenizer`, `chat-render`, `chat-reload`, `chat-jump`, `name` | 18 | Chat state, generation, prompt injection, model/tokenizer services, and render/runtime services. Prompt entry operations use revision-checked documents. |

## Explicitly unsupported browser UI or DOM commands

| Commands | Count | Required behavior |
|---|---:|---|
| `panels`, `bg`, `input`, `setinput`, `popup`, `buttons`, `pick-icon`, `is-mobile`, `clipboard-get`, `clipboard-set`, `beep` | 11 | Return `CapabilityUnsupportedError` with the command capability identifier. Never access browser DOM, clipboard, audio, or viewport from the core runtime. |

## Classification notes

The sections total 101 distinct names. `gen` and `genraw` route through generation services. `inject` and related commands mutate prompt state. `chat-render`, `chat-reload`, and `chat-jump` need host runtime/render capabilities, while the pure transformations can execute without UI access. `bg`, panels, dialogs, clipboard, mobile detection, and audio have no neutral core equivalent.

Variable command coverage is sourced from the separate variable command registration module. The seven upstream scopes are global, preset, character, chat, message, script, and extension. `MESSAGE` records include chat, message, and swipe identity. `SCRIPT` and `EXTENSION` records carry stable owner identifiers.
