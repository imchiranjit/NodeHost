import 'package:flutter/material.dart';

import 'features/dashboard/dashboard.dart';

void main() => runApp(const NodeHostApp());

class NodeHostApp extends StatelessWidget {
  const NodeHostApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'NodeHost',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
            useMaterial3: true, colorSchemeSeed: const Color(0xff187a62)),
        darkTheme: ThemeData(
            useMaterial3: true,
            colorSchemeSeed: const Color(0xff5fcda8),
            brightness: Brightness.dark),
        home: const Dashboard(),
      );
}
