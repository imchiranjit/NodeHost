'use strict'
const [mode, ...args] = process.argv.slice(2)
if (mode === 'argv') {
  console.log('ARGV=' + JSON.stringify(args))
  process.exitCode = 19
} else if (mode === 'hidden') {
  process.stdin.setRawMode(true)
  process.stdout.write('SYNTHETIC_PROMPT:')
  process.stdin.once('data', bytes => {
    process.stdin.setRawMode(false)
    console.log('INPUT_LENGTH=' + bytes.length)
    process.stdin.pause()
  })
} else if (mode === 'output') {
  const line = 'X'.repeat(127) + '\n'
  let batches = 0
  const timer = setInterval(() => {
    const deadline = performance.now() + 12
    while (performance.now() < deadline) Math.sqrt(performance.now())
    process.stdout.write(line.repeat(128))
    if (++batches === 32) {
      clearInterval(timer)
      process.stdout.write('FLOW_COMPLETE\n')
    }
  }, 65)
} else if (mode === 'child') {
  const { spawn } = require('node:child_process')
  const child = spawn('/system/bin/sleep', ['30'], { stdio: 'inherit' })
  console.log('CHILD_PID=' + child.pid)
}
