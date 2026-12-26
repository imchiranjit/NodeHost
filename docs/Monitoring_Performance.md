# Monitoring performance

The scheduler allows one pending sample. Collection and Room writes run off the Android main thread and off the supervisor executor. Sampling slows when the monitor is away, the screen is off, Android saver or thermal pressure is active, or target count is high. The app uses separate cadence for PSS, descendant discovery, Android device status and connector scraping. Storage and export jobs use a separate bounded worker.

## Physical observations

A Xiaomi 2201116PI ran two disposable Node.js origins. The instrumentation issued 32 loopback HTTP requests about 200 ms apart in each measurement window. One 6.73-second disabled window measured median 5.07 ms and sample p95 56.03 ms. One 6.70-second high-refresh window measured median 6.17 ms and sample p95 10.41 ms. Android application-process CPU time was 479 ms disabled and 857 ms monitoring enabled. That app CPU figure includes instrumentation and excludes standalone Node process CPU. The six observed collection-thread CPU readings ranged from 28.84 to 44.21 ms. High-refresh observations included extra instrumentation calls for timing. These short windows measure collector and local request behavior. Battery drain and sustained background hosting need longer measurements.

The implementation caches child-discovery results between 10-second windows and keeps only the proc status fields it uses. The release acceptance report records any subsequent measurements. [Device results](Device_Test_Results_V0.6.0.md)

## Release run

The same paired 32-request loop on v0.6.0 produced these observations.

| Mode | Window | HTTP median | Sample p95 | Android app-process CPU |
|---|---:|---:|---:|---:|
| Disabled | 6.85 s | 8.21 ms | 57.84 ms | 714 ms |
| High refresh | 6.74 s | 8.23 ms | 10.86 ms | 1,064 ms |

Six high-refresh collection-thread readings ranged from 26.68 to 59.97 ms with a median of 36.49 ms. They include process and device collection and exclude subsequent SQLite persistence and UI work. Startup and periodic work make individual samples variable. The small paired windows do not establish improved tail latency or a battery-saving effect.
