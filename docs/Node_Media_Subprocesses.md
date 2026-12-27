# Node.js media subprocesses

Managed Node.js projects inherit absolute native executable locations through `FFMPEG_PATH` and `FFPROBE_PATH` when the media runtime verifies. NodeHost adds the packaged commands to the managed project's PATH through symlinks, and uses the same mechanism in terminal sessions and managed npm commands.

```js
const { spawn } = require('node:child_process')

const probe = spawn(process.env.FFPROBE_PATH, [
  '-v', 'error', '-show_format', '-show_streams', '-of', 'json',
  'authorized fixture.mp4',
])
probe.stdout.pipe(process.stdout)
probe.stderr.pipe(process.stderr)
probe.on('close', code => { process.exitCode = code ?? 1 })
```

For ESM, import `spawn` from `node:child_process`. The same absolute path works with `execFile`. Use an explicit argument array and handle errors and exit status. Trusted server descendants in their original process group are cleaned up when NodeHost stops the server. Desktop binaries or npm wrappers that insist on their own executable have separate compatibility requirements.
