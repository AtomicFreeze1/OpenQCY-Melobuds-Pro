import 'dart:async';

import 'commands.dart';
import 'eq.dart';
import 'packet.dart';

/// What the EQ writer needs from the connection. Kept abstract so the
/// write/verify/fallback logic can be tested against simulated earbuds.
abstract class EqTransport {
  /// Sends a 0xFF-framed packet to the command characteristic.
  Future<void> sendCommand(List<int> packet);

  /// Writes raw bytes to the EQ characteristic (0000000B).
  /// Returns false if the device has no such characteristic.
  Future<bool> writeEqCharacteristic(List<int> data);

  /// Reads the EQ state the earbuds currently use (null if unavailable).
  Future<EqParams?> readBack();
}

/// The ways an EQ curve can be delivered to QCY earbuds.
enum EqWriteMethod { charV2, charV1, cmdV2, cmdV1 }

enum EqWriteStatus {
  /// The earbuds report exactly what we asked for.
  confirmed,

  /// Sent, but the earbuds cannot report their EQ, so it can't be checked.
  sentUnconfirmed,

  /// The earbuds reported a different curve after every method was tried.
  rejected,

  /// A newer request replaced this one before it ran.
  superseded,
}

class EqWriteResult {
  const EqWriteResult(this.status, {this.method, this.deviceState, this.gainFolded = false});

  final EqWriteStatus status;
  final EqWriteMethod? method;
  final EqParams? deviceState;

  /// True if master gain had to be folded into the bands.
  final bool gainFolded;

  bool get ok =>
      status == EqWriteStatus.confirmed || status == EqWriteStatus.sentUnconfirmed;
}

/// Delivers EQ settings reliably:
///  1. every value is clamped to the device limit before sending,
///  2. requests run one at a time; a newer request supersedes queued ones,
///  3. after each write the earbuds are read back and compared,
///  4. if they did not take it, the next delivery method is tried,
///  5. the method that worked is remembered for next time,
///  6. if the earbuds ignore master gain, it is folded into the bands,
///  7. every device call has a timeout, so nothing can hang the app.
class EqWriter {
  EqWriter(
    this._t, {
    this.limitDb = 8,
    this.settle = const Duration(milliseconds: 300),
    this.callTimeout = const Duration(seconds: 3),
    EqWriteMethod? preferred,
    this.directFormat = EqFormat.v2,
  }) : preferred = preferred;

  final EqTransport _t;
  final double limitDb;
  final Duration settle;
  final Duration callTimeout;

  /// Method that last worked (persist this between sessions).
  EqWriteMethod? preferred;

  /// Layout the EQ characteristic uses (learned from reads).
  EqFormat directFormat;

  /// Whether the earbuds honour master gain (null = unknown yet).
  bool? masterGainSupported;

  Future<void> _queue = Future.value();
  int _generation = 0;

  /// Applies a full curve. Never throws.
  Future<EqWriteResult> apply(EqParams target) {
    final gen = ++_generation;
    final run = _queue.then((_) async {
      if (gen != _generation) return const EqWriteResult(EqWriteStatus.superseded);
      try {
        return await _apply(_sanitize(target));
      } catch (_) {
        return const EqWriteResult(EqWriteStatus.rejected);
      }
    });
    _queue = run.then((_) {}, onError: (_) {});
    return run;
  }

  /// Switches to a built-in preset. Never throws.
  Future<EqWriteResult> applyPreset(int index) {
    final gen = ++_generation;
    final run = _queue.then((_) async {
      if (gen != _generation) return const EqWriteResult(EqWriteStatus.superseded);
      try {
        return await _applyPreset(index);
      } catch (_) {
        return const EqWriteResult(EqWriteStatus.rejected);
      }
    });
    _queue = run.then((_) {}, onError: (_) {});
    return run;
  }

  EqParams _sanitize(EqParams p) {
    double c(double v) => v.isNaN ? 0 : v.clamp(-limitDb, limitDb).toDouble();
    return p.copyWith(
      presetIndex: p.presetIndex.clamp(0, 255),
      masterGainDb: c(p.masterGainDb),
      bands: [
        for (final b in p.bands)
          b.copyWith(
            freqHz: b.freqHz.clamp(1, 65535),
            gainDb: c(b.gainDb),
            q: (b.q.isNaN || b.q <= 0) ? 1.0 : b.q.clamp(0.1, 20.0).toDouble(),
          ),
      ],
    );
  }

  List<EqWriteMethod> _order() {
    final char = directFormat == EqFormat.v1 ? EqWriteMethod.charV1 : EqWriteMethod.charV2;
    final all = <EqWriteMethod>[char, EqWriteMethod.cmdV2, EqWriteMethod.cmdV1];
    final p = preferred;
    if (p != null) {
      all
        ..remove(p)
        ..insert(0, p);
    }
    return all;
  }

  Future<bool> _send(EqWriteMethod m, EqParams p) async {
    try {
      switch (m) {
        case EqWriteMethod.charV2:
          return await _t
              .writeEqCharacteristic(buildEqDirectBody(p, EqFormat.v2))
              .timeout(callTimeout);
        case EqWriteMethod.charV1:
          return await _t
              .writeEqCharacteristic(buildEqDirectBody(p, EqFormat.v1))
              .timeout(callTimeout);
        case EqWriteMethod.cmdV2:
          await _t.sendCommand(buildEqV2Command(p)).timeout(callTimeout);
          return true;
        case EqWriteMethod.cmdV1:
          await _t
              .sendCommand(packCommand(0x20, buildEqV1Body(p)))
              .timeout(callTimeout);
          return true;
      }
    } catch (_) {
      return false;
    }
  }

  Future<EqParams?> _read() async {
    await Future<void>.delayed(settle);
    try {
      return await _t.readBack().timeout(callTimeout);
    } catch (_) {
      return null;
    }
  }

  bool _masterOk(EqParams want, EqParams got) =>
      (want.masterGainDb - got.masterGainDb).abs() <= 0.6;

  Future<EqWriteResult> _apply(EqParams target) async {
    var want = target;
    var folded = false;
    if (masterGainSupported == false && want.masterGainDb != 0) {
      want = _fold(want);
      folded = true;
    }

    EqParams? lastSeen;
    var anyReadable = false;
    final sentWith = <EqWriteMethod>[];

    for (final m in _order()) {
      if (!await _send(m, want)) continue;
      sentWith.add(m);
      final got = await _read();
      if (got == null) continue;
      anyReadable = true;
      lastSeen = got;
      if (!eqBandsMatch(want.bands, got.bands)) continue;

      // Bands arrived. Check master gain separately.
      if (want.masterGainDb != 0 && !_masterOk(want, got)) {
        masterGainSupported = false;
        final f = _fold(want);
        if (await _send(m, f)) {
          final again = await _read();
          if (again != null && eqBandsMatch(f.bands, again.bands)) {
            preferred = m;
            return EqWriteResult(EqWriteStatus.confirmed,
                method: m, deviceState: again, gainFolded: true);
          }
          lastSeen = again ?? lastSeen;
        }
        continue;
      }
      if (want.masterGainDb != 0) masterGainSupported = true;
      preferred = m;
      return EqWriteResult(EqWriteStatus.confirmed,
          method: m, deviceState: got, gainFolded: folded);
    }

    if (!anyReadable && sentWith.isNotEmpty) {
      return EqWriteResult(EqWriteStatus.sentUnconfirmed,
          method: sentWith.first, gainFolded: folded);
    }
    return EqWriteResult(EqWriteStatus.rejected, deviceState: lastSeen);
  }

  EqParams _fold(EqParams p) => p.copyWith(
        masterGainDb: 0,
        bands: foldGainIntoBands(p.bands, p.masterGainDb, limitDb: limitDb),
      );

  Future<EqWriteResult> _applyPreset(int index) async {
    final i = index.clamp(0, 255);
    final attempts = <Future<bool> Function()>[
      () => _t.writeEqCharacteristic(buildEqDirectPreset(i)).timeout(callTimeout),
      () async {
        await _t.sendCommand(buildEqPresetSelectCommand(i)).timeout(callTimeout);
        return true;
      },
    ];
    EqParams? lastSeen;
    var anyReadable = false;
    var sent = false;
    for (final attempt in attempts) {
      bool ok;
      try {
        ok = await attempt();
      } catch (_) {
        ok = false;
      }
      if (!ok) continue;
      sent = true;
      final got = await _read();
      if (got == null) continue;
      anyReadable = true;
      lastSeen = got;
      if (got.presetIndex == i) {
        return EqWriteResult(EqWriteStatus.confirmed, deviceState: got);
      }
    }
    if (sent && !anyReadable) {
      return const EqWriteResult(EqWriteStatus.sentUnconfirmed);
    }
    return EqWriteResult(EqWriteStatus.rejected, deviceState: lastSeen);
  }
}
