import 'dart:convert';

/// Bounds control strings before the renderer sees them. OSC, DCS, APC, PM
/// and SOS are discarded, including any host clipboard or hyperlink requests.
class TerminalOutput {
  TerminalOutput(void Function(String) write)
      : _decoder = const Utf8Decoder(allowMalformed: true)
            .startChunkedConversion(_TerminalTextSink(write));

  final ByteConversionSink _decoder;
  final List<int> _sequence = [];
  int _state = 0;
  bool _closed = false;
  static final _csi = RegExp(r'^[<=>?]?(?:[0-9]{0,4};)*[0-9]{0,4}[ -/]*$');

  void add(List<int> bytes) {
    final visible = <int>[];
    for (final byte in bytes) {
      switch (_state) {
        case 0:
          if (byte == 27) {
            _sequence.add(byte);
            _state = 1;
          } else {
            visible.add(byte);
          }
        case 1:
          if (byte == 91) {
            _sequence.add(byte);
            _state = 2;
          } else if (const [93, 80, 88, 94, 95].contains(byte)) {
            _sequence.clear();
            _state = 3;
          } else if (byte == 27) {
            _sequence
              ..clear()
              ..add(byte);
          } else if (byte >= 32 && byte < 48) {
            _sequence.add(byte);
            _state = 5;
          } else {
            visible.addAll(_sequence);
            visible.add(byte);
            _reset();
          }
        case 2:
        case 5:
          final finalByte = _state == 2 ? 64 : 48;
          if (byte == 27) {
            _sequence
              ..clear()
              ..add(byte);
            _state = 1;
          } else if (byte == 24 || byte == 26) {
            _reset();
          } else if (byte >= finalByte && byte <= 126) {
            if (_sequence.length < 256 && (_state != 2 || _validCsi(byte))) {
              visible.addAll(_sequence);
              visible.add(byte);
            }
            _reset();
          } else if (_sequence.length < 256) {
            _sequence.add(byte);
          }
        case 3:
          if (byte == 7 || byte == 24 || byte == 26) {
            _reset();
          } else if (byte == 27) {
            _state = 4;
          }
        case 4:
          if (byte == 92 || byte == 7) {
            _reset();
          } else if (byte != 27) {
            _state = 3;
          }
      }
    }
    if (visible.isNotEmpty) _decoder.add(visible);
  }

  bool _validCsi(int finalByte) {
    final parameters = String.fromCharCodes(_sequence.skip(2));
    if (!_csi.hasMatch(parameters)) return false;
    if (finalByte != 109)
      return finalByte != 98 || (int.tryParse(parameters) ?? 1) <= 500;
    // xterm 4.0.0 expects the complete color operands for extended SGR.
    final values =
        parameters.split(';').map((part) => int.tryParse(part) ?? 0).toList();
    for (var i = 0; i < values.length; i++) {
      if (values[i] != 38 && values[i] != 48) continue;
      if (i + 1 >= values.length) return false;
      final operands = switch (values[i + 1]) { 2 => 3, 5 => 1, _ => 0 };
      if (operands == 0 ||
          i + 1 + operands >= values.length ||
          values.skip(i + 2).take(operands).any((value) => value > 255))
        return false;
      i += 1 + operands;
    }
    return true;
  }

  void _reset() {
    _sequence.clear();
    _state = 0;
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _decoder.close();
  }
}

class _TerminalTextSink implements Sink<String> {
  _TerminalTextSink(this.write);
  final void Function(String) write;

  @override
  void add(String data) => write(data);

  @override
  void close() {}
}
