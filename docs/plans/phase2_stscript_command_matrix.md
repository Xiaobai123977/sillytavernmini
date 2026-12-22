# STscript upstream command classification matrix

The inventory was extracted from the top-level `SlashCommand.fromProps(...)` registrations in `sillytavern/public/scripts/slash-commands.js`. It contains exactly 100 registrations. Nested named arguments, imported registrations, and extension-provided commands are excluded.

Batch 2.1 implements deterministic value and control-flow operations through the frozen script contract. Commands that access application state or extension behavior use facade-backed executors. Browser DOM and device UI features require an explicit host capability.

## Pure script, control-flow, and value commands

| Commands | Count | Batch 2.1 contract |
|---|---:|---|
| `pass`, `delay`, `fuzzy`, `trimtokens`, `trimstart`, `trimend`, `upper`, `lower`, `substr`, `replace`, `test`, `match`, `array-wrap`, `array-unwrap` | 14 | Parse and evaluate locally, with bounded execution and deterministic values. |
| `prompt-post-processing` | 1 | Deterministic transformation over an explicitly supplied prompt value. |
| `?` | 1 | Help metadata lookup from the frozen command registry. |

## Facade or extension-backed commands

| Commands | Count | Required host contract |
|---|---:|---|
| `api`, `api-url`, `impersonate`, `instruct`, `instruct-on`, `instruct-off`, `instruct-state`, `context`, `char-find`, `char-create`, `char-update`, `char-duplicate`, `char-get`, `char-delete`, `rename-char` | 15 | Provider configuration, settings/context, and character/resource facades with optimistic revisions. |
| `delchat`, `renamechat`, `getchatname`, `closechat`, `tempchat`, `forcesave`, `chat-manager` | 7 | Chat facade operations and session lifecycle. UI-only sub-actions still require capability checks. |
| `message-role`, `message-name`, `sendas`, `sys`, `sysname`, `comment`, `single`, `bubble`, `flat`, `continue`, `regenerate`, `swipe`, `go`, `sysgen`, `ask`, `delname`, `send`, `trigger`, `hide`, `unhide`, `member-get`, `member-disable`, `member-enable`, `member-add`, `member-remove`, `member-up`, `member-down`, `member-peek`, `member-count`, `delswipe`, `addswipe`, `reroll-pick` | 32 | Message index resolution, chat generation and swipe contracts, world/trigger hooks, and group/member operations. Negative indices address the complete persisted message list. |
| `messages`, `tokens`, `model`, `gen`, `genraw`, `stop`, `abort`, `inject`, `listinjects`, `flushinject`, `getpromptentry`, `setpromptentry`, `pm-render`, `tokenizer`, `chat-render`, `chat-reload`, `chat-jump`, `run` | 18 | Chat state, generation, prompt injection, model/tokenizer services, runtime and render services, plus Quick Reply extension execution for `run` through `executeQuickReplyByName`. Prompt entry operations use revision-checked documents. |

## Browser UI or notification commands

| Commands | Count | Required behavior |
|---|---:|---|
| `echo`, `panels`, `bg`, `input`, `setinput`, `popup`, `buttons`, `pick-icon`, `is-mobile`, `clipboard-get`, `clipboard-set`, `beep` | 12 | `echo` uses the browser notification UI through a notification bridge or reports an unsupported capability. The remaining commands require explicit browser or device UI capabilities. Core runtime code must not access the DOM, clipboard, audio, or viewport directly. |

## Classification notes

The sections total exactly 100 distinct top-level registrations. `run` calls the Quick Reply extension implementation `executeQuickReplyByName` and therefore needs extension-backed execution. `echo` invokes `toastr.*` browser notifications and is not side-effect-free. `gen` and `genraw` route through generation services. `inject` and related commands mutate prompt state. `chat-render`, `chat-reload`, and `chat-jump` need host runtime/render capabilities.

Variable command coverage is sourced from the separate variable command registration module. The seven upstream scopes are global, preset, character, chat, message, script, and extension. `MESSAGE` records include chat, message, and swipe identity. `SCRIPT` and `EXTENSION` records carry stable owner identifiers.
