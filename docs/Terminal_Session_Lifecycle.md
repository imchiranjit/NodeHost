# Terminal session lifecycle

The supervisor serializes registry access and owns six states. `CREATING` reserves capacity, `STARTING` waits for the packaged broker to exec its child, and `RUNNING` accepts input. `CLOSING` prevents new input and closes the outbound control pipe. `EXITED` carries the child’s exit code. `FAILED` indicates startup, transport, or supervisor interruption. The live capacity defaults to three sessions, separately from hosting slots. Twelve recent records include both live and completed sessions.

A Flutter attachment is independent of the process. Switching tabs changes the active attachment and preserves existing renderer instances. After Activity recreation, opening Terminal or selecting a recent session reconnects to the native registry in the same Android process. A replacement supervisor restores only recent metadata and marks any previously active rows interrupted. Interactive sessions are excluded from boot restoration.

The broker owns a session leader with a controlling tty and a reserved primary group ID. Close hangs up the master, signals the primary group, checks adopted children from the same tty session, and reaps its leader. The kernel tty performs Ctrl+C and Ctrl+Z signal delivery and treats Ctrl+D as EOF in canonical mode. The supervisor never accepts a target PID from Flutter. A process that deliberately creates an independent session can leave the cleanup scope. Android itself can stop the app and its processes under resource, background, or force-stop rules.

Use **Keep terminals in the foreground service** to request ongoing Android retention. The notification shows terminal count and a terminal-only stop action. The existing server wake-lock setting applies to managed servers. Project deletion waits for associated live terminals to close.

See [device results](Device_Test_Results_V0.7.0.md) for the measured detach and cleanup scenarios.
