# Terminal security

NodeHost's terminal is a local trusted developer feature. A shell or script can access application-private files available to NodeHost’s Android UID. The validated project directory is the starting directory. File-manager path validation does not confine subsequent shell operations. Opening a project or importing files never executes its code.

The default environment starts from an empty process environment. NodeHost sets its own terminal home, temporary directory, Android utility and bundled command paths, npm defaults and terminal variables. An active project environment profile must be selected per launch. Startup-file variables, preload options, linker overrides and terminal-owned variables are excluded from profile injection. Managed registry tokens and tunnel credentials are not copied into terminal configuration. Interactive npm uses its bundled certificate validation and disables install lifecycle scripts by default. npm can read a project’s own configuration during an explicit command. The managed adapter retains its existing registry and lifecycle policy.

Shell and REPL history files are disabled by default. Optional saved history is entered separately by the user. It never captures raw keystrokes or arbitrary stdin. Opt-in project history and transcripts live in private application storage outside project exports. Output can contain secrets printed by commands. Clearing scrollback or disabling persistence removes retained transcript data associated with that action. Persistent storage is disabled for new sessions by default.

The terminal byte filter drops OSC, DCS, APC, PM and SOS control strings, including OSC clipboard and hyperlink controls, and bounds CSI parameters before rendering. Clipboard reads require a user action. A multiline paste can submit commands immediately, depending on the foreground application and its paste mode. Paste strips embedded escape characters before forwarding the text.

No public shell endpoint, SSH daemon, arbitrary PID control, privileged permission or downloaded executable path is provided by the terminal service.
