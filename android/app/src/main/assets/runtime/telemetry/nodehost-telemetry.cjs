'use strict';

const fs = require('node:fs');
const { performance, monitorEventLoopDelay } = require('node:perf_hooks');
const file = process.env.NODEHOST_TELEMETRY_FILE;
const generation = process.env.NODEHOST_TELEMETRY_GENERATION;
const npmWrapper = process.argv[1] === process.env.NODEHOST_TELEMETRY_NPM_WRAPPER;
if (!npmWrapper) {
  delete process.env.NODEHOST_TELEMETRY_FILE;
  delete process.env.NODEHOST_TELEMETRY_GENERATION;
  delete process.env.NODEHOST_TELEMETRY_NPM_WRAPPER;
}

if (file && generation && !npmWrapper) {
  const delay = monitorEventLoopDelay({ resolution: 20 });
  delay.enable();
  let previous = performance.eventLoopUtilization();
  const temp = file + '.sample';
  const timer = setInterval(() => {
    if (!fs.existsSync(file + '.active')) {
      delay.disable();
      clearInterval(timer);
      return;
    }
    const current = performance.eventLoopUtilization();
    const usage = performance.eventLoopUtilization(current, previous);
    previous = current;
    try {
      const data = {
        generation, pid: process.pid, uptimeSeconds: process.uptime(),
        ...process.memoryUsage(), eventLoopUtilization: usage.utilization,
        eventLoopP99Ms: delay.count ? delay.percentile(99) / 1e6 : null,
        activeResources: process.getActiveResourcesInfo?.().length,
      };
      fs.writeFileSync(temp, JSON.stringify(data), {
        flag: fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_TRUNC |
          fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK,
        mode: 0o600,
      });
      fs.renameSync(temp, file);
    } catch {
      // Sampling is best effort. Application execution owns the process.
    } finally {
      delay.reset();
    }
  }, 5000).unref();
}
