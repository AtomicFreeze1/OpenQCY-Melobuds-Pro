import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:melo_control/core/qcy/eq.dart';
import 'package:melo_control/core/qcy/eq_writer.dart';
import 'package:melo_control/core/qcy/packet.dart';

const freqs = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];

/// Simulated earbuds. Each flag decides which delivery path they accept.
class FakeEarbuds implements EqTransport {
  FakeEarbuds({
    this.acceptCmdV2 = false,
    this.acceptCmdV1 = false,
    this.acceptChar = false,
    this.charFormat = EqFormat.v2,
    this.hasChar = true,
    this.canReadBack = true,
    this.honourMasterGain = true,
    this.readThrows = false,
    this.writeHangs = false,
  });

  final bool acceptCmdV2;
  final bool acceptCmdV1;
  final bool acceptChar;
  final EqFormat charFormat;
  final bool hasChar;
  final bool canReadBack;
  final bool honourMasterGain;
  final bool readThrows;
  final bool writeHangs;

  EqParams state = defaultEqParams(presetIndex: 1, frequencies: freqs);
  final log = <String>[];

  void _store(EqParams p) {
    state = honourMasterGain ? p : p.copyWith(masterGainDb: 0);
  }

  @override
  Future<void> sendCommand(List<int> packet) async {
    if (writeHangs) await Completer<void>().future;
    final cmds = parsePacket(packet);
    for (final c in cmds) {
      log.add('cmd 0x${c.opcode.toRadixString(16)}');
      if (c.opcode == 0x22 && c.params.length == 3) {
        state = state.copyWith(presetIndex: c.params[0]);
      } else if (c.opcode == 0x22 && acceptCmdV2) {
        _store(parseEqV2Params(c.params)!);
      } else if (c.opcode == 0x20 && acceptCmdV1) {
        _store(parseEqV1Params(c.params)!);
      }
    }
  }

  @override
  Future<bool> writeEqCharacteristic(List<int> data) async {
    if (writeHangs) await Completer<void>().future;
    if (!hasChar) return false;
    log.add('char ${data.length}');
    if (data.length == 1) {
      state = state.copyWith(presetIndex: data[0]);
      return true;
    }
    if (!acceptChar) return true; // written, but ignored
    final f = detectEqFormat(data, expectedBands: 10);
    if (f != charFormat) return true; // wrong layout: ignored
    _store(parseEqData(data, expectedBands: 10)!);
    return true;
  }

  @override
  Future<EqParams?> readBack() async {
    if (readThrows) throw StateError('read failed');
    if (!canReadBack) return null;
    return state;
  }
}

EqParams curve(List<double> gains, {double master = 0, int preset = 1}) =>
    EqParams(
      presetIndex: preset,
      masterGainDb: master,
      bands: [
        for (var i = 0; i < freqs.length; i++)
          EqBand(freqHz: freqs[i], gainDb: gains[i]),
      ],
    );

final bassy = curve([6, 5, 3, 1, 0, 0, 0, 0, 1, 2]);

EqWriter writer(FakeEarbuds d, {EqFormat format = EqFormat.v2}) => EqWriter(
      d,
      settle: Duration.zero,
      callTimeout: const Duration(milliseconds: 200),
      directFormat: format,
    );

void main() {
  group('EqWriter delivers and verifies', () {
    test('earbuds that only take the EQ characteristic (v2)', () async {
      final d = FakeEarbuds(acceptChar: true);
      final w = writer(d);
      final r = await w.apply(bassy);
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.method, EqWriteMethod.charV2);
      expect(eqBandsMatch(bassy.bands, d.state.bands), isTrue);
    });

    test('earbuds that only take the characteristic in v1 layout', () async {
      final d = FakeEarbuds(acceptChar: true, charFormat: EqFormat.v1);
      final r = await writer(d, format: EqFormat.v1).apply(bassy);
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.method, EqWriteMethod.charV1);
    });

    test('earbuds that only take command 0x22 fall back correctly', () async {
      final d = FakeEarbuds(acceptCmdV2: true);
      final w = writer(d);
      final r = await w.apply(bassy);
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.method, EqWriteMethod.cmdV2);
      expect(w.preferred, EqWriteMethod.cmdV2);
    });

    test('earbuds that only take command 0x20 (v1)', () async {
      final d = FakeEarbuds(acceptCmdV1: true);
      final r = await writer(d).apply(bassy);
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.method, EqWriteMethod.cmdV1);
    });

    test('remembered method is tried first next time', () async {
      final d = FakeEarbuds(acceptCmdV2: true);
      final w = writer(d)..preferred = EqWriteMethod.cmdV2;
      await w.apply(bassy);
      expect(d.log.first, 'cmd 0x22');
    });

    test('earbuds that refuse everything: rejected, no exception', () async {
      final d = FakeEarbuds();
      final before = d.state;
      final r = await writer(d).apply(bassy);
      expect(r.status, EqWriteStatus.rejected);
      expect(eqBandsMatch(before.bands, d.state.bands), isTrue);
    });

    test('earbuds that cannot report EQ: sent but unconfirmed', () async {
      final d = FakeEarbuds(acceptCmdV2: true, canReadBack: false);
      final r = await writer(d).apply(bassy);
      expect(r.status, EqWriteStatus.sentUnconfirmed);
      expect(r.ok, isTrue);
    });

    test('readback errors are survived', () async {
      final d = FakeEarbuds(acceptCmdV2: true, readThrows: true);
      final r = await writer(d).apply(bassy);
      expect(r.ok, isTrue);
    });

    test('hanging writes time out instead of freezing the app', () async {
      final d = FakeEarbuds(writeHangs: true);
      final r = await writer(d).apply(bassy).timeout(const Duration(seconds: 5));
      expect(r.status, EqWriteStatus.rejected);
    });

    test('no EQ characteristic: commands are used', () async {
      final d = FakeEarbuds(hasChar: false, acceptCmdV2: true);
      final r = await writer(d).apply(bassy);
      expect(r.method, EqWriteMethod.cmdV2);
    });
  });

  group('Boost (master gain)', () {
    test('honoured master gain is sent as is', () async {
      final d = FakeEarbuds(acceptChar: true);
      final w = writer(d);
      final r = await w.apply(bassy.copyWith(masterGainDb: 4));
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.gainFolded, isFalse);
      expect(d.state.masterGainDb, closeTo(4, 0.01));
      expect(w.masterGainSupported, isTrue);
    });

    test('ignored master gain is folded into the bands', () async {
      final d = FakeEarbuds(acceptChar: true, honourMasterGain: false);
      final w = writer(d);
      final r = await w.apply(curve(List.filled(10, 0), master: 3));
      expect(r.status, EqWriteStatus.confirmed);
      expect(r.gainFolded, isTrue);
      expect(w.masterGainSupported, isFalse);
      for (final b in d.state.bands) {
        expect(b.gainDb, closeTo(3, 0.01));
      }
    });
  });

  group('Safety', () {
    test('values beyond the device limit are clamped', () async {
      final d = FakeEarbuds(acceptChar: true);
      await writer(d).apply(curve(List.filled(10, 40), master: 99));
      for (final b in d.state.bands) {
        expect(b.gainDb, lessThanOrEqualTo(8));
      }
      expect(d.state.masterGainDb, lessThanOrEqualTo(8));
    });

    test('NaN values become 0 instead of corrupting the packet', () async {
      final d = FakeEarbuds(acceptChar: true);
      final r = await writer(d).apply(curve(List.filled(10, double.nan)));
      expect(r.status, EqWriteStatus.confirmed);
      for (final b in d.state.bands) {
        expect(b.gainDb, 0);
      }
    });

    test('rapid slider moves: only the latest curve is applied', () async {
      final d = FakeEarbuds(acceptChar: true);
      final w = writer(d);
      final futures = [
        for (var g = 1; g <= 5; g++) w.apply(curve(List.filled(10, g.toDouble()))),
      ];
      final results = await Future.wait(futures);
      expect(results.last.status, EqWriteStatus.confirmed);
      expect(d.state.bands.first.gainDb, closeTo(5, 0.01));
      expect(
        results.where((r) => r.status == EqWriteStatus.superseded).length,
        greaterThanOrEqualTo(3),
      );
    });
  });

  group('Presets', () {
    test('preset switch is confirmed by readback', () async {
      final d = FakeEarbuds();
      final r = await writer(d).applyPreset(3);
      expect(r.status, EqWriteStatus.confirmed);
      expect(d.state.presetIndex, 3);
    });

    test('preset via command when there is no characteristic', () async {
      final d = FakeEarbuds(hasChar: false);
      final r = await writer(d).applyPreset(4);
      expect(r.status, EqWriteStatus.confirmed);
      expect(d.log.single, 'cmd 0x22');
    });
  });

  group('EQ helpers', () {
    test('v1 payloads are not misread as v2', () {
      final v1 = buildEqV1Body(bassy);
      expect(detectEqFormat(v1, expectedBands: 10), EqFormat.v1);
      final parsed = parseEqData(v1, expectedBands: 10)!;
      expect(parsed.bands.length, 10);
      expect(parsed.bands.first.gainDb, closeTo(6, 0.01));
    });

    test('v2 payloads are detected', () {
      expect(detectEqFormat(buildEqV2Body(bassy), expectedBands: 10), EqFormat.v2);
    });

    test('bass control lifts lows only and never exceeds the limit', () {
      final flat = curve(List.filled(10, 0));
      final shaped = shapeBands(flat.bands, bassDb: 6);
      expect(shaped[0].gainDb, closeTo(6, 0.01));
      expect(shaped[2].gainDb, closeTo(4.5, 0.01));
      expect(shaped[5].gainDb, 0);
      final extreme = shapeBands(curve(List.filled(10, 8)).bands, bassDb: 8);
      for (final b in extreme) {
        expect(b.gainDb, lessThanOrEqualTo(8));
      }
    });
  });
}
