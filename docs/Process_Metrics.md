# Process measurements

The supervisor associates a primary process with a project, generation, role, PID, launcher PID, process group, process start ticks, elapsed start time and optional npm operation ID. The launcher emits two opt-in identity records on stderr before target execution. The reader checks the owner UID, parent, process group and captured start ticks. An exited handle, zombie or reused PID invalidates observations.

| Measurement | Source and units |
|---|---|
| CPU utilization | Delta of user plus system ticks from proc stat divided by elapsed monotonic time and sysconf clock ticks per second |
| One-core basis | 100 percent means one logical CPU was busy for the measured interval. Calls using several cores can exceed 100 percent |
| Total-capacity basis | One-core utilization divided by the number of logical CPUs |
| Average and peak CPU | Time-weighted mean and maximum over valid deltas for the current observed identity |
| CPU time | Cumulative user, system and total CPU time from proc stat, in milliseconds |
| Resident and virtual memory | VmRSS, VmHWM, VmSize and VmSwap from proc status, in bytes |
| Proportional memory | Pss from smaps_rollup where Android permits access |
| Threads | Thread count from proc stat |
| Uptime | Android elapsed realtime since the supervisor registered the process |
| Health response | Most recent successful supervisor probe duration in milliseconds |

The first CPU observation needs a second valid counter sample before a utilization value appears. Unavailable procfs fields and invalid deltas stay null. Summing RSS readings across processes could count shared mappings more than once. Device-wide CPU, per-process traffic and an OS native heap breakdown are unavailable.

Bounded child discovery checks immediate parent, group and UID. The inspector lists visible group descendants and labels their lower-bound count. With an npm script the primary process is the npm wrapper. A separately identified Node child can provide cooperative telemetry. Related processes contribute no duplicate totals.
