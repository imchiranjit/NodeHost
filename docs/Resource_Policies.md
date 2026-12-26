# Resource policies and alerts

Every project starts with resource policy disabled. A project can opt into sustained CPU and RSS warnings and select notification, stop or restart for each threshold. The default thresholds are notification-oriented and remain disabled until enabled on the project.

Thresholds require both sustained elapsed time and consecutive measured samples. Missing readings and large gaps restart the evaluation window. A value must then fall 10 percent below its threshold to re-arm the alert and the cooldown must expire. The supervisor rechecks generation, process handle, identity, policy and freshness before acting. Manual stop and package coordination take priority. Resource restarts use the existing shutdown sequence and a separate rolling per-project 30-minute budget. Execution history records the resource reason. Android battery, memory, storage and thermal warnings are advisory.

The optional V8 old-generation heap setting accepts 16–8192 MiB, applies on the next launch and detects conflicts with existing Node flags. RSS also includes native memory and external allocations. Child memory has separate process ownership.

Alerts support acknowledgement, dismissal and a bounded history. Android notifications are opt-in and subject to Android's permission.
