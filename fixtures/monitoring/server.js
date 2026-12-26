'use strict';

const { spawn } = require('node:child_process');
const http = require('node:http');
const { performance } = require('node:perf_hooks');
let busy = false;
let allocation;
let release;
let child;

http.createServer((request, response) => {
  switch (request.url) {
    case '/cpu':
      if (!busy) {
        busy = true;
        const deadline = performance.now() + 6500;
        const cycle = () => {
          const slice = performance.now() + 65;
          while (performance.now() < slice) Math.sqrt(performance.now());
          if (performance.now() < deadline) setTimeout(cycle, 20);
          else busy = false;
        };
        setTimeout(cycle, 20);
      }
      break;
    case '/memory':
      if (!allocation) {
        allocation = Buffer.alloc(32 * 1024 * 1024, 0x6e);
        release = setTimeout(() => { allocation = undefined; }, 18_000);
        release.unref();
      }
      break;
    case '/child':
      if (!child) {
        child = spawn(process.execPath, ['-e', 'setTimeout(() => {}, 5000)'],
          { stdio: 'ignore' });
        child.once('exit', () => { child = undefined; });
      }
      break;
    case '/short':
      setTimeout(() => process.exit(0), 150).unref();
      break;
    case '/crash':
      setTimeout(() => process.exit(9), 150).unref();
      break;
    default:
      break;
  }
  response.setHeader('content-type', 'application/json');
  response.end(JSON.stringify({ pid: process.pid, child: child?.pid, allocated: allocation?.length ?? 0 }));
}).listen(Number(process.env.PORT), '127.0.0.1');
