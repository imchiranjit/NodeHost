# Terminal command compatibility

NodeHost launches Android’s `/system/bin/sh`. System commands and flags depend on the Android build. The supported workflow uses shell built-ins for commands such as `cd`, `pwd`, `echo`, `printf`, and `read`, plus available Android utilities such as `ls`, `cat`, `sleep`, and `stty`. Check `command -v` and the utility’s own usage on the target device. Bash, GNU utilities, desktop native addons, and Linux distributions are outside this release.

The PATH prepends a session bin directory containing symlinks to the same verified APK Node and npm helper executables. The helper executes Node with the bundled npm CLI as its first argument. This preserves separate arguments and resolves `node` and `npm` from child scripts that inherit PATH. The helper does not install or download Android binaries.

```sh
node --version
npm --version
node server.js
node
npm ls
npm install
npm ci
npm run start
```

`NODE_REPL` runs Node interactively. `DIRECT_PROCESS` takes a validated JavaScript entrypoint and argument vector. The explicit npm presets accept `--version`, `ls`, selected `run` scripts, and project-root `install` or `ci` with a restricted set of options. Direct dependency presets coordinate with the existing mutation lock and reject workspace manifests. Shell commands retain normal trusted developer access and can change files independently of managed package jobs. The app reconciles observed manifest changes and checks dependency fingerprints before managed starts.

The Node REPL history file is disabled. `TERM=xterm-256color`, `COLORTERM=truecolor`, and `LANG=C.UTF-8` describe the terminal baseline. `LINES` and `COLUMNS` are initial environment hints. Query `stty size` or Node’s TTY `rows` and `columns` for the current kernel window size. The terminal supports common ANSI color, motion, erasure, scrollback, and alternate-buffer controls. Exact VT or xterm compatibility varies by sequence and program. Test shell job control on the target Android build.

## Git

When the Git runtime is available, project and general shells resolve `git` and its HTTPS helper from the APK through executable symlinks. Native built-ins such as status, diff, branch, add, commit, fetch, pull and push retain Git's command-line behavior. Local filesystem remotes can be used in the trusted shell. SSH, desktop scripts and managed account credential injection are unavailable. Use graphical Source Control for coordinated mutations and scoped authentication. [Git runtime and limitations](Git_Runtime.md)
