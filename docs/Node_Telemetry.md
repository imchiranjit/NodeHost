# Cooperative Node.js telemetry

Enable **Cooperative Node.js telemetry** in Monitoring settings and restart the project. NodeHost verifies the CommonJS preload against the APK runtime manifest and invokes it through Node's environment options. The project entry may be CommonJS or ESM. On compatible npm scripts the wrapper passes the telemetry handoff to its Node child. The reader accepts that child's records only if descendant discovery matches its PID.

The module publishes Node-reported RSS, V8 heap used and allocated, external allocations, array buffers, uptime, active resource count, event-loop utilization and p99 delay. Units are bytes, seconds, count, ratio and milliseconds. Event-loop delay uses a five-second observation window and a 20 ms histogram resolution.

The handoff uses an app-private generation-specific file and atomic replacement. The reader validates message size, age, generation, observed PID and numeric ranges. The unreferenced timer checks its active marker and shuts down after that marker disappears. The preload adds no network listener. Missing telemetry leaves available OS collection active.

Imported projects run under NodeHost's UID, so telemetry is cooperative and labeled self-reported. The private exchange associates messages with an expected launch. It provides no security isolation between code sharing the UID. Automatic resource actions use verified OS CPU or RSS.
