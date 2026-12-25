# Restart policies

| Mode | Automatic recovery decision |
|---|---|
| NEVER | Leaves an exited server stopped or failed for manual action. Existing projects default to this mode. |
| ON_FAILURE | Retries after a nonzero exit, startup timeout or a configured health-driven failure. |
| ALWAYS | Retries after an unexpected clean or nonzero exit. |
| UNLESS_STOPPED | Retries while the current supervisor session wants the project running. |

An explicit Stop cancels a pending restart for every mode. Disabled and removed projects cannot be restarted. A supervisor restart ends the previous session; boot restoration follows separate opt-in settings.

The retry delay grows exponentially up to a maximum. An optional jitter factor between 75% and 100% of the calculated delay spreads retries. Failures that age out of the failure window stop contributing to the backoff exponent. The maximum consecutive retry budget still applies until the user explicitly starts a new episode or the server stays healthy for the configured reset interval. The dashboard shows the scheduled attempt and countdown. A launch-time configuration, dependency or capacity error ends that attempt as failed.

A tunnel is stopped before the reservation is released. Turn on **Restore an active tunnel after recovery** to let a replacement server reopen a connector that was active when the failure occurred. Recovery checks the current tunnel configuration and readiness. Boot tunnel consent is independent.

| Default setting | Value |
|---|---|
| Policy | NEVER |
| Maximum retry attempts | 5 |
| Initial and maximum delay | 1 second and 60 seconds |
| Multiplier | 2 |
| Failure window | 10 minutes |
| Sustained healthy reset | 5 minutes |
| Jitter and tunnel restoration | Off |
