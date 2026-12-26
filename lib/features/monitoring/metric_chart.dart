import 'package:flutter/material.dart';

import 'monitoring_data.dart';

class MetricChart extends StatefulWidget {
  const MetricChart({super.key, required this.rows, required this.metric});
  final List<MonitoringMap> rows;
  final String metric;

  @override
  State<MetricChart> createState() => _MetricChartState();
}

class _MetricChartState extends State<MetricChart> {
  int? selectedTime;

  @override
  Widget build(BuildContext context) {
    final points = widget.rows;
    final valid = points.where((row) => row['value'] is num).toList();
    if (valid.isEmpty) {
      return const Padding(
        padding: EdgeInsets.symmetric(vertical: 24),
        child: Text('No measured points in this range.'),
      );
    }
    final minTime = points.first['timestampMs'] as int;
    final maxTime = points.last['timestampMs'] as int;
    final point = valid.reduce((a, b) => selectedTime == null
        ? b
        : ((a['timestampMs'] as int) - selectedTime!).abs() <
                ((b['timestampMs'] as int) - selectedTime!).abs()
            ? a
            : b);
    final theme = Theme.of(context);
    final actual = metricValue(point['value'], point['unit']);
    final quality = point['quality']?.toString().replaceAll('_', ' ');
    final measurement =
        '${clockLabel(point['timestampMs'])} · $actual · ${quality ?? "Unknown"}';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(measurement, style: theme.textTheme.titleMedium),
        Text(
            '${point['validCount']} valid · ${point['missingCount']} missing · ${point['source']}',
            style: theme.textTheme.bodySmall),
        const SizedBox(height: 12),
        LayoutBuilder(builder: (context, constraints) {
          void select(Offset position) {
            final fraction =
                (position.dx / constraints.maxWidth).clamp(0.0, 1.0);
            setState(() => selectedTime =
                minTime + ((maxTime - minTime) * fraction).round());
          }

          return Semantics(
            label: '${metricLabels[widget.metric]} history. $measurement',
            onIncrease: () => setState(() => selectedTime =
                (selectedTime ?? minTime) + (maxTime - minTime) ~/ 10),
            onDecrease: () => setState(() => selectedTime =
                (selectedTime ?? maxTime) - (maxTime - minTime) ~/ 10),
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTapDown: (details) => select(details.localPosition),
              onHorizontalDragUpdate: (details) =>
                  select(details.localPosition),
              child: SizedBox(
                height: 170,
                width: double.infinity,
                child: CustomPaint(
                  painter: _Plot(
                    points,
                    point,
                    theme.colorScheme.primary,
                    theme.colorScheme.outlineVariant,
                  ),
                ),
              ),
            ),
          );
        }),
        Row(
          children: [
            Expanded(child: Text(clockLabel(minTime))),
            Expanded(
              child: Text(clockLabel(maxTime), textAlign: TextAlign.end),
            ),
          ],
        ),
      ],
    );
  }
}

class _Plot extends CustomPainter {
  const _Plot(this.points, this.selected, this.color, this.grid);
  final List<MonitoringMap> points;
  final MonitoringMap selected;
  final Color color;
  final Color grid;

  @override
  void paint(Canvas canvas, Size size) {
    const inset = 5.0;
    final width = size.width - inset * 2;
    final height = size.height - inset * 2;
    if (width <= 0 || height <= 0) return;
    final trace = Paint()
      ..color = color
      ..strokeWidth = 2
      ..isAntiAlias = true;
    final guide = Paint()..color = grid;
    for (final fraction in [0.0, 0.25, 0.5, 0.75, 1.0]) {
      final y = inset + fraction * height;
      canvas.drawLine(Offset(inset, y), Offset(size.width - inset, y), guide);
    }
    final start = points.first['timestampMs'] as int;
    final span =
        ((points.last['timestampMs'] as int) - start).clamp(1, 1 << 52);
    final values = points.map((row) => row['value']).whereType<num>();
    final maximum = values.fold<double>(0, (a, b) => b > a ? b.toDouble() : a);
    final top = maximum <= 0 ? 1.0 : maximum;
    final gaps = <int>[];
    int? lastTime;
    for (final row in points) {
      final time = row['timestampMs'] as int;
      if (lastTime != null && time > lastTime) gaps.add(time - lastTime);
      lastTime = time;
    }
    gaps.sort();
    final typicalGap = gaps.isEmpty ? 0 : gaps[gaps.length ~/ 2];

    Offset position(MonitoringMap row) => Offset(
        inset + ((row['timestampMs'] as int) - start) / span * width,
        inset + (1 - (row['value'] as num) / top) * height);
    final previous = <String, MonitoringMap>{};
    for (final row in points) {
      final series =
          '${row['projectId']}/${row['processType']}/${row['processGeneration']}';
      if (row['value'] is! num) {
        previous.remove(series);
        continue;
      }
      final current = position(row);
      final prior = previous[series];
      if (prior != null &&
          (row['timestampMs'] as int) - (prior['timestampMs'] as int) <=
              typicalGap * 2) {
        canvas.drawLine(position(prior), current, trace);
      } else {
        canvas.drawCircle(current, 2.2, trace);
      }
      previous[series] = row;
    }
    final active = position(selected);
    canvas.drawLine(Offset(active.dx, inset),
        Offset(active.dx, size.height - inset), guide);
    canvas.drawCircle(active, 5, trace);
  }

  @override
  bool shouldRepaint(covariant _Plot oldDelegate) =>
      oldDelegate.points != points ||
      oldDelegate.selected != selected ||
      oldDelegate.color != color ||
      oldDelegate.grid != grid;
}
