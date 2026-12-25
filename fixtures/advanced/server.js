const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const port = Number(process.env.PORT);
const args = process.argv.slice(2);
const mode = args[0] || 'server';
const hasFixtureSecret = process.env.FIXTURE_SECRET === 'nodehost-instrumentation-secret';
let healthy = true;

if (hasFixtureSecret) console.log('Redaction fixture:', process.env.FIXTURE_SECRET);

const server = http.createServer((request, response) => {
  switch (request.url) {
    case '/health':
      response.statusCode = healthy ? 204 : 503;
      return response.end();
    case '/fail-health':
      healthy = false;
      return response.end('OK');
    case '/log-marker':
      console.log('stdout marker after burst');
      console.error('stderr marker after burst');
      return response.end('OK');
    case '/restore-health':
      healthy = true;
      return response.end('OK');
    default:
      return response.end(JSON.stringify({
        pid: process.pid,
        port,
        args,
        flags: process.execArgv,
        hasFixtureSecret,
        npmEvent: process.env.npm_lifecycle_event || null,
        spawnNode: mode === 'check-spawn'
          ? spawnSync('node', ['-p', '40 + 2'], { encoding: 'utf8' }).stdout?.trim()
          : null,
      }));
  }
});

const restartMarker = path.join(process.env.TMPDIR || '.', 'advanced-fixture-started');
const firstCrash = mode === 'crash-once' && !fs.existsSync(restartMarker);
if (firstCrash) fs.writeFileSync(restartMarker, '1');
if (mode === 'crash' || firstCrash) {
  setTimeout(() => process.exit(17), 450);
} else {
  setTimeout(() => server.listen(port, process.env.HOST), mode === 'delayed' ? 1800 : 0);
}

if (mode === 'logs') {
  for (let line = 0; line < 9000; line++) {
    (line % 2 ? process.stdout : process.stderr).write(`fixture line ${line} ${'x'.repeat(50)}\n`);
  }
}

process.on('SIGTERM', () => {
  if (mode === 'ignore-term') return;
  console.log('Graceful SIGTERM');
  server.close(() => process.exit(0));
});
