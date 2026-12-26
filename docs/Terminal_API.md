# Terminal API

Control uses the local MethodChannel `nodehost/control/v1`. Prefix the methods below with `terminal.`. Session methods require both `sessionId` and `generation`.

| Method | Arguments and result |
|---|---|
| `runtimeInfo` | Verified runtime availability, ABI, shell and TERM |
| `create` | `confirmed`, `sessionType`, optional `projectId`, `workingDirectory`, `title`, `columns`, `rows`, `loadEnvironmentProfile`, `entrypoint`, `arguments`, `confirmMutation`. Returns the initial snapshot |
| `list`, `snapshot` | Recent metadata or one session snapshot |
| `attach`, `detach` | Attach or detach this Flutter engine from a native session |
| `write` | `bytes` as an Android byte array, 1 to 4,096 bytes |
| `resize` | 2 to 500 columns and rows. Snapshot dimensions update after native ioctl acknowledgement |
| `sendSignal` | `SIGINT` injects the conventional terminal interrupt character. `TERMINATE` requests lifecycle closure |
| `close`, `closeAll`, `closeProject` | Stop sessions. Project closure requires `projectId` and `confirmed` |
| `rename`, `forget` | Set `title` or remove a completed session and its transcript |
| `getScrollback` | `offset` returns `offset`, `end`, `dropped`, and up to 32 KiB as binary `bytes` |
| `clearScrollback` | Clears the retained byte ring and transcript. Returns the next byte offset |
| `history.list`, `history.clear`, `history.remember` | Session-scoped invocation. Optional `query`. Remember requires `command` and `confirmed` |
| `history.configure`, `settings.get`, `settings.update` | Read or update bounded preferences |

Snapshots distinguish the session and generation, project association, lifecycle, attachment, verified PID and process group when available, timestamps and exit result. The dedicated `nodehost/terminal/events/v1` EventChannel publishes coalesced `terminal.changed` notifications. Pull bytes by offset and reconcile current metadata after subscription or a missed notification. The EventChannel carries no PTY bytes or plaintext secrets.

Common errors include `PTY_RUNTIME_UNAVAILABLE`, `PTY_CREATION_FAILED`, `PTY_EXEC_FAILED`, `TERMINAL_SESSION_NOT_FOUND`, `TERMINAL_SESSION_LIMIT_REACHED`, `TERMINAL_GENERATION_CHANGED`, `TERMINAL_INPUT_FAILED`, `TERMINAL_RESIZE_FAILED`, and `TERMINAL_PERMISSION_DENIED`.
