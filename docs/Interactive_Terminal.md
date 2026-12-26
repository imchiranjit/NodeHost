# Interactive terminal

Open **Terminal** from the dashboard to create a general shell, project shell, or Node REPL. Project details reopen project sessions. The file manager can open a terminal in the current or selected directory and run selected `.js`, `.cjs`, and `.mjs` files. The editor can launch a saved JavaScript file, open a shell in its directory, run an npm script, or reconnect to a project session. For a dirty editor tab, choose **Save and Run**, **Run Last Saved Version**, or **Cancel**. The package manager offers npm terminal actions alongside its managed operations.

Each creation prompts for trusted local access. Project launches can load the active environment profile, including its configured secrets. The selected profile name appears in the status line. Terminal-run servers have an independent lifecycle from registered NodeHost servers. Run managed hosting from the project controls when you want health checks, crash recovery, tunnel coordination, or managed startup.

Tap the rendering area or the keyboard icon to open the software keyboard. The scrolling key row offers one-shot modifiers, cursor keys, editing keys, and dedicated Ctrl combinations. Long-press to select text and choose **Copy selection**. Use the menu to paste, find retained lines, clear scrollback, rename a session, change font size, or close sessions. Ctrl+Shift+C and Ctrl+Shift+V invoke the corresponding explicit clipboard actions. Multi-line paste asks for confirmation by default. Programs that enable bracketed paste receive its delimiters.

**Terminal settings** includes font, cursor, theme, scrollback, session limits, history and foreground-service retention. Manually saved commands can be recalled into the terminal without appending Enter. Saved commands may contain secrets. Persistent history and transcripts start disabled. Recent session metadata can restore selection after recreation. A new supervisor never recreates interactive processes from it.

See [supported commands](Terminal_Command_Compatibility.md) and [security](Terminal_Security.md).
