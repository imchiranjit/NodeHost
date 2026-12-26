# Resource monitoring

Open **Monitoring** on the dashboard or **Monitor** in project details. Inspect active server, npm and Cloudflare processes, Android status, application-wide network counters, project storage, recent alerts and historical measurements. Project monitoring includes supervisor controls and links to policy editing and storage management.

Balanced defaults to four seconds on the monitoring screen and 20 seconds in the background. Low power uses at least 20 seconds. High refresh uses a one-second visible interval. Screen-off, battery-saver and thermal pressure use the background interval. With eight or more targets the minimum becomes five seconds. Device snapshots refresh at most every 15 seconds, PSS at most every 30 seconds during visible sampling and tunnel scrapes every eight seconds visible or 30 seconds in the background. Hosting activity continues to own the foreground service and any wake lock.

| Quality | Meaning |
|---|---|
| MEASURED | Observed through the stated native source, Android API or connector metric |
| ESTIMATED | Partial filesystem scan or bounded child enumeration |
| SELF_REPORTED | Data provided by Node through the optional preload |
| AGGREGATED | Arithmetic summary derived from observations |
| STALE | A prior value retained between expensive observations or an aged health probe |
| UNAVAILABLE | Null value with a reason where known |

Device readings include logical CPU count, total and available RAM, low-memory state, app-volume storage, Android release and architecture, battery level, charging status and source, power saving, battery temperature and thermal severity. Sources include Android ActivityManager, StatFs, Build, the battery broadcast and PowerManager. Thermal status is Android's severity signal. Battery temperature comes from the battery broadcast.

Retention stores up to one hour of raw points, 24 hours of minute summaries and seven days of 15-minute summaries. A global row cap, apportioned across the three tiers, can reduce retention under load. The default cap is 30,000 rows. Longer-range summaries carry min, max, average, valid observations and missing observations. The chart respects process generations and available observations. History and alerts have separately scoped clear actions.

See [process measurements](Process_Metrics.md), [network scope](Network_Monitoring.md), [storage scope](Storage_Analysis.md), and [device observations](Device_Test_Results_V0.6.0.md).
