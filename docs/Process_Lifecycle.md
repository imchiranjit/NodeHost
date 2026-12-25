# Process lifecycle

| Observed state | Entry and exit conditions |
|---|---|
| STOPPED | Initial state or confirmed manual shutdown. Start validates the project and reserves the port. |
| STARTING | A managed launcher exists and readiness is pending. A successful readiness observation starts serving status. A timeout stops the launcher with a failure reason. |
| RUNNING | The process is alive and the configured readiness check succeeded. It may become unhealthy, stop, exit, or enter recovery. |
| UNHEALTHY | An enabled local health check failed its configured threshold. Successful checks restore RUNNING. The failure can request a stop and policy-driven restart. |
| RESTARTING | The previous launch and connector have ended. A scheduled retry or manual restart can initiate a new generation. Stop cancels the request. |
| STOPPING | Stop was requested. The connector is stopped before the Node process, after which terminal status is reconciled. |
| FAILED | A launch exited unexpectedly, timed out, or exhausted recovery. A new user start can initiate another generation. |

The scheduler serializes commands and transitions, while each process has an independent generation and run ID. Repeating Start on an active or retrying server or Stop on an idle server is safe. Install jobs have independent status and prevent concurrent execution or dependency mutation for their project.

NodeHost reserves configured ports among managed projects. It checks whether the local port can be bound before launching. A reservation persists until the launcher and its connector have ended. The supervisor never signals a listener discovered by port. An unrelated application can bind between the check and Node’s listen, or during physical connector teardown. A Node project should bind its expected address and fail on bind errors. TCP and HTTP checks measure reachability. They cannot authenticate listener identity.

## Group identity and termination

The Java child handle and its private control pipe identify the exact launcher instance. The launcher owns its child process group; it keeps the leader reserved until group cleanup. Closing the control pipe requests SIGTERM for that group. The native launcher sends SIGKILL when the configured grace expires. It also cleans up the group when the leader exits. Stdout and stderr remain open for asynchronous draining. On supervisor death, EOF and the Linux parent-death signal initiate cleanup. PIDs and process start ticks in history are diagnostic and are never used to adopt or signal a process after restart.

An imported process can deliberately escape its group by changing session or process group. Those descendants are beyond the launcher’s cleanup guarantee. App force-stop is respected. Android may kill the app or its children as part of system resource and power management.

## Health and exposure

The default startup readiness check is local TCP. An enabled profile can select process-only, TCP, or HTTP checks. HTTP uses a local path, a bounded status-line read, an absolute timeout, and an expected status code list. It sends GET requests, so configure an inexpensive, read-only endpoint. Redirects are never followed. Metrics include response time, last success, consecutive outcomes and error text. Node health, tunnel connection, and external Cloudflare observations are separate. Process-only readiness cannot qualify a server for a tunnel. A connector is stopped after an unexpected Node exit before the supervisor releases the reservation or launches a new origin.

See [restart policies](Restart_Policies.md) for the retry decision.
