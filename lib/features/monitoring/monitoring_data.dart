import '../../platform.dart';

typedef MonitoringMap = Map<String, dynamic>;

Future<dynamic> monitor(String method, [MonitoringMap args = const {}]) =>
    NodeHost.call('monitoring.$method', args);

MonitoringMap asMap(dynamic value) =>
    value is Map ? NodeHost.map(value) : <String, dynamic>{};

List<MonitoringMap> asRows(dynamic value) =>
    value is List ? NodeHost.maps(value) : <MonitoringMap>[];

const metricLabels = {
  'cpuPercent': 'CPU · one logical core',
  'cpuCapacityPercent': 'CPU · total logical capacity',
  'cpuAveragePercent': 'Average CPU · one core',
  'cpuPeakPercent': 'Peak CPU · one core',
  'userCpuTimeMs': 'User CPU time',
  'systemCpuTimeMs': 'System CPU time',
  'cpuTimeMs': 'Total CPU time',
  'memoryRssBytes': 'Resident memory (RSS)',
  'memoryPssBytes': 'Proportional memory (PSS)',
  'memoryPeakRssBytes': 'Peak RSS',
  'memoryVirtualBytes': 'Virtual memory',
  'memorySwapBytes': 'Swap',
  'nodeRss': 'Node-reported RSS',
  'nodeHeapTotal': 'V8 heap allocated',
  'nodeHeapUsed': 'V8 heap used',
  'nodeExternal': 'Node external memory',
  'nodeArrayBuffers': 'Node array buffers',
  'nodeUptimeSeconds': 'Node runtime uptime',
  'nodeEventLoopUtilization': 'Event loop utilization',
  'nodeEventLoopP99Ms': 'Event loop delay (p99)',
  'nodeActiveResources': 'Node active resources',
  'threads': 'Threads',
  'observedGroupChildren': 'Observed process-group children',
  'uptimeMs': 'Supervisor uptime',
  'healthResponseMs': 'Health check response',
  'uidDownloadRate': 'Download rate · NodeHost UID',
  'uidUploadRate': 'Upload rate · NodeHost UID',
  'uidReceivedBytes': 'Bytes received · NodeHost UID',
  'uidTransmittedBytes': 'Bytes sent · NodeHost UID',
  'networkReceivedBytes': 'Per-process bytes received',
  'networkTransmittedBytes': 'Per-process bytes sent',
  'networkTransport': 'Network transport',
  'networkAvailable': 'Active network',
  'networkValidated': 'Android network validation',
  'networkMetered': 'Metered network',
  'availableRamBytes': 'Available RAM',
  'totalRamBytes': 'Total RAM',
  'availableDiskBytes': 'Available storage',
  'totalDiskBytes': 'Total storage',
  'batteryPercent': 'Battery level',
  'batteryStatus': 'Battery status',
  'batteryTemperature': 'Battery temperature',
  'chargingSource': 'Power source',
  'batterySaver': 'Battery saver',
  'thermalStatus': 'Thermal status',
  'lowMemory': 'Android low-memory state',
  'logicalCores': 'Logical CPU cores',
  'deviceCpuPercent': 'Whole-device CPU',
  'androidVersion': 'Android version',
  'architecture': 'Architecture',
  'tunnelConnections': 'Registered connector connections',
  'tunnelRequests': 'Connector requests',
  'tunnelRequestErrors': 'Connector proxy errors',
  'tunnelInFlight': 'Connector in-flight requests',
  'tunnelReconnectEpisodes': 'Observed reconnect episodes',
  'tunnelProtocol': 'Connector transport protocol',
  'tunnelBandwidth': 'Per-tunnel bandwidth',
};

const roles = {
  'NODE_SERVER': 'Node.js server',
  'NPM_SCRIPT': 'npm script',
  'NPM_INSTALL': 'npm job',
  'INTERACTIVE_TERMINAL': 'Interactive terminal',
  'GIT_OPERATION': 'Git operation',
  'CLOUDFLARED': 'Cloudflare connector',
};

const ranges = {
  'LAST_1_MINUTE': 'Last minute',
  'LAST_5_MINUTES': 'Last 5 minutes',
  'LAST_15_MINUTES': 'Last 15 minutes',
  'LAST_1_HOUR': 'Last hour',
  'LAST_24_HOURS': 'Last 24 hours',
  'LAST_7_DAYS': 'Last 7 days',
};

String clockLabel(dynamic value) {
  if (value is! num) return 'Awaiting sample';
  final time = DateTime.fromMillisecondsSinceEpoch(value.toInt());
  String pad(int number) => number.toString().padLeft(2, '0');
  return '${pad(time.hour)}:${pad(time.minute)}:${pad(time.second)}';
}

String formatBytes(num value) {
  var size = value.toDouble();
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  var index = 0;
  while (size.abs() >= 1024 && index < units.length - 1) {
    size /= 1024;
    index++;
  }
  return '${size.toStringAsFixed(index == 0 ? 0 : 1)} ${units[index]}';
}

String metricValue(dynamic raw, dynamic unit) {
  if (raw == null) return 'Unavailable';
  if (raw is bool) return raw ? 'Yes' : 'No';
  if (raw is! num) return raw.toString().replaceAll('_', ' ');
  return switch (unit) {
    'bytes' => formatBytes(raw),
    'bytes_per_second' => '${formatBytes(raw)}/s',
    'percent' ||
    'percent_one_core' ||
    'percent_total_capacity' =>
      '${raw.toStringAsFixed(1)}%',
    'ratio' => '${(raw * 100).toStringAsFixed(1)}%',
    'ms' => '${raw.toStringAsFixed(1)} ms',
    'seconds' => '${raw.toStringAsFixed(1)} s',
    'celsius' => '${raw.toStringAsFixed(1)} °C',
    _ => raw.toString(),
  };
}

String uptimeLabel(dynamic milliseconds) {
  if (milliseconds is! num) return 'Uptime unavailable';
  final duration = Duration(milliseconds: milliseconds.toInt());
  final minutes = duration.inMinutes.remainder(60);
  return duration.inHours > 0
      ? '${duration.inHours}h ${minutes}m'
      : '${minutes}m ${duration.inSeconds.remainder(60)}s';
}
