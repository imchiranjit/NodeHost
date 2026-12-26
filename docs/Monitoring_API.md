# Monitoring channel API

Methods extend nodehost/control/v1. Events use nodehost/events/v1.

| Methods after monitoring. | Behavior |
|---|---|
| status, start, stop, configure, visible | Read or update settings. The visible call refreshes a 30-second foreground sampling lease |
| snapshot, projectSnapshot, processSnapshot | Fetch bounded current observations. Project scope accepts projectId. Process scope requires generation |
| device.snapshot, network.snapshot, tunnel.snapshot | Read the latest scoped observations |
| history | Query project, role, metric, range, aggregation and up to 500 points |
| export | Select an Android Documents destination explicitly and return a job ID. Uses the history filters and CSV or JSON format |
| clearHistory | Clears metric history after confirmation |
| storage.scan, storage.snapshot, storage.cancel, job | Start or inspect a scan, cancel by job ID, or check storage and export progress |
| policy.get, policy.update, policy.remove | Read or change project policy or default thresholds |
| alerts.list, alerts.acknowledge, alerts.dismiss, alerts.clear | List alerts, change status by alert ID or clear after confirmation |

Supported ranges are LAST_1_MINUTE, LAST_5_MINUTES, LAST_15_MINUTES, LAST_1_HOUR, LAST_24_HOURS and LAST_7_DAYS. Aggregation supports AVERAGE, MINIMUM and MAXIMUM. Metric keys match the snapshot, for example cpuPercent, memoryRssBytes and uidDownloadRate. Application and device history uses APPLICATION_UID and ANDROID_DEVICE roles with includeDevice enabled. Process rows contain scope, project and generation, process identity, wall time, monotonic time and sample interval. Each metric carries value, unit, source, quality and reason.

Events include monitoring.sampleBatch, monitoring.alert, monitoring.storageProgress, monitoring.storageCompleted, monitoring.exportCompleted, monitoring.policyChanged and monitoring.historyCleared. A batch event signals that a new snapshot can be requested. Reconnect and sequence gaps use the existing snapshot path.

Errors include PROCESS_NOT_FOUND, INVALID_RESOURCE_POLICY, INVALID_ARGUMENT, MONITORING_UNAVAILABLE, STORAGE_SCAN_CANCELLED and MONITORING_EXPORT_FAILED. Unavailable individual observations remain null. Export rows include metric units, source, quality, valid and missing counts and summary values. Destination access comes directly from Android Documents.
