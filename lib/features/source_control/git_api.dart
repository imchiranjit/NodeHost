import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';

typedef GitRow = Map<String, dynamic>;

class GitApi {
  const GitApi([this.projectId]);
  final String? projectId;

  Future<dynamic> call(String method, [GitRow values = const {}]) =>
      NodeHost.call(method.startsWith('github.') ? method : 'git.$method', {
        if (projectId != null) 'projectId': projectId,
        ...values,
      });

  Future<GitRow> read(String method, [GitRow values = const {}]) async =>
      NodeHost.map(await call(method, values));

  Future<List<GitRow>> rows(String method, [GitRow values = const {}]) async =>
      NodeHost.maps(await call(method, values));

  Future<GitRow?> run(BuildContext context, String method, String title,
      [GitRow values = const {}]) async {
    GitRow job;
    try {
      job = await read(method, values);
    } on PlatformException catch (error) {
      if (error.code != 'GIT_SERVER_RUNNING' || !context.mounted) rethrow;
      if (!await confirmAction(
          context,
          'Stop server and continue?',
          'NodeHost will stop this project’s server and associated tunnel before changing source files.',
          'Stop and continue')) return null;
      job = await read(method, {...values, 'stopServer': true});
    }
    if (!context.mounted) return null;
    final result = await watch(context, job, title);
    if (result == null) return null;
    if (result['state'] == 'FAILED' || result['state'] == 'INTERRUPTED') {
      throw PlatformException(
        code: result['errorCode'] as String? ?? 'GIT_OPERATION_FAILED',
        message:
            result['message'] as String? ?? 'The operation was interrupted.',
      );
    }
    return result['state'] == 'CANCELLED' ? null : result;
  }

  Future<GitRow?> watch(BuildContext context, GitRow job, String title) =>
      showDialog<GitRow>(
        context: context,
        barrierDismissible: false,
        builder: (_) => _GitJobDialog(api: this, job: job, title: title),
      );
}

class _GitJobDialog extends StatefulWidget {
  const _GitJobDialog(
      {required this.api, required this.job, required this.title});
  final GitApi api;
  final GitRow job;
  final String title;

  @override
  State<_GitJobDialog> createState() => _GitJobDialogState();
}

class _GitJobDialogState extends State<_GitJobDialog> {
  late GitRow job = widget.job;
  Timer? poll;
  StreamSubscription<GitRow>? events;
  bool reading = false, cancelRequested = false;
  String? progress, error;

  @override
  void initState() {
    super.initState();
    events = NodeHost.events.listen((event) {
      if (event['type'] != 'git.operationProgress') return;
      final payload = NodeHost.map(event['payload'] ?? {});
      if (payload['jobId'] == job['jobId'] && payload['progress'] != null) {
        setState(() => progress = payload['progress'] as String);
      }
    }, onError: (_) {});
    poll = Timer.periodic(const Duration(milliseconds: 450), (_) => update());
    unawaited(update());
  }

  Future<void> update({bool cancel = false}) async {
    if (reading) {
      cancelRequested = cancelRequested || cancel;
      return;
    }
    reading = true;
    try {
      final result = await widget.api.read(
          cancel ? 'jobs.cancel' : 'jobs.status', {'jobId': job['jobId']});
      if (!mounted) return;
      if (result['completedAt'] != null || result['state'] == 'INTERRUPTED') {
        poll?.cancel();
        Navigator.pop(context, result);
      } else {
        setState(() {
          if (job['step'] != result['step']) progress = null;
          job = result;
          error = null;
        });
      }
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      reading = false;
      if (mounted && cancelRequested && poll?.isActive == true) {
        cancelRequested = false;
        unawaited(update(cancel: true));
      }
    }
  }

  @override
  void dispose() {
    poll?.cancel();
    events?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => PopScope(
        canPop: false,
        child: AlertDialog(
          title: Text(widget.title),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                const LinearProgressIndicator(),
                const SizedBox(height: 16),
                Semantics(
                  liveRegion: true,
                  child: Text(job['state'] == 'CANCELLING'
                      ? 'Cancelling…'
                      : job['step'] as String? ?? 'Waiting for Git'),
                ),
                if (progress != null) Text(progress!),
                if (error != null) ErrorNotice(error!),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: job['state'] == 'CANCELLING'
                  ? null
                  : () => update(cancel: true),
              child: const Text('Cancel operation'),
            ),
            if (error != null)
              TextButton(
                  onPressed: () => Navigator.pop(context),
                  child: const Text('Close')),
          ],
        ),
      );
}

Future<GitRow?> gitFields(
  BuildContext context,
  String title,
  String action,
  Map<String, String> fields, {
  GitRow initial = const {},
  Map<String, String> flags = const {},
  Set<String> secret = const {},
  Set<String> multiline = const {},
  String? note,
}) {
  final values = {...initial};
  return showDialog<GitRow>(
    context: context,
    builder: (context) => StatefulBuilder(
      builder: (context, change) => AlertDialog(
        title: Text(title),
        content: SizedBox(
          width: 460,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                if (note != null) Text(note),
                for (final field in fields.entries)
                  Padding(
                    padding: const EdgeInsets.only(top: 12),
                    child: TextFormField(
                      initialValue: (values[field.key] ?? '').toString(),
                      decoration: InputDecoration(labelText: field.value),
                      obscureText: secret.contains(field.key),
                      enableSuggestions: !secret.contains(field.key),
                      autocorrect: !secret.contains(field.key),
                      maxLines: multiline.contains(field.key) ? 3 : 1,
                      onChanged: (value) => values[field.key] = value,
                    ),
                  ),
                for (final flag in flags.entries)
                  CheckboxListTile(
                    value: values[flag.key] == true,
                    onChanged: (value) =>
                        change(() => values[flag.key] = value == true),
                    contentPadding: EdgeInsets.zero,
                    title: Text(flag.value),
                  ),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
              onPressed: () => Navigator.pop(context, values),
              child: Text(action)),
        ],
      ),
    ),
  );
}

Future<T?> gitPage<T>(BuildContext context, Widget page) =>
    Navigator.of(context).push<T>(MaterialPageRoute(builder: (_) => page));

void gitNotice(BuildContext context, String message) =>
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(message)));
