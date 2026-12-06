import 'dart:typed_data';

/// One parametric EQ band (QCY EQ v2 format).
class EqBand {
  const EqBand({
    required this.freqHz,
    required this.gainDb,
    this.q = 1.0,
    this.bandType = 0,
  });

  final int freqHz;
  final double gainDb;
  final double q;
  final int bandType;

  EqBand copyWith({
    int? freqHz,
    double? gainDb,
    double? q,
    int? bandType,
  }) {
    return EqBand(
      freqHz: freqHz ?? this.freqHz,
      gainDb: gainDb ?? this.gainDb,
      q: q ?? this.q,
      bandType: bandType ?? this.bandType,
    );
  }
}

class EqParams {
  const EqParams({
    required this.presetIndex,
    required this.masterGainDb,
    required this.bands,
  });

  final int presetIndex;
  final double masterGainDb;
  final List<EqBand> bands;

  EqParams copyWith({
    int? presetIndex,
    double? masterGainDb,
    List<EqBand>? bands,
  }) {
    return EqParams(
      presetIndex: presetIndex ?? this.presetIndex,
      masterGainDb: masterGainDb ?? this.masterGainDb,
      bands: bands ?? this.bands,
    );
  }
}

class EqFeature {
  const EqFeature({
    required this.bandCount,
    required this.minDb,
    required this.maxDb,
    required this.frequencies,
  });

  final int bandCount;
  final double minDb;
  final double maxDb;
  final List<int> frequencies;
}

const meloBudsProEq = EqFeature(
  bandCount: 10,
  minDb: 8,
  maxDb: 8,
  frequencies: [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000],
);

int _clampGainCentidb(double db, double limit) {
  final centidb = (db * 100).round().clamp(-1270, 1270);
  final max = (limit * 100).round();
  return centidb.clamp(-max, max);
}

int _readInt16Le(List<int> data, int offset) {
  final view = ByteData.sublistView(Uint8List.fromList(data));
  return view.getInt16(offset, Endian.little);
}

void _writeInt16Le(List<int> out, int value) {
  final bytes = ByteData(2)..setInt16(0, value, Endian.little);
  out.addAll(bytes.buffer.asUint8List());
}

void _writeUint16Le(List<int> out, int value) {
  final bytes = ByteData(2)..setUint16(0, value, Endian.little);
  out.addAll(bytes.buffer.asUint8List());
}

List<EqBand> flatEqBands(List<int> frequencies) {
  return [
    for (final f in frequencies)
      EqBand(freqHz: f, gainDb: 0, q: 1.0, bandType: 0),
  ];
}

EqParams defaultEqParams({
  int presetIndex = 1,
  List<int>? frequencies,
}) {
  final freqs = frequencies ?? meloBudsProEq.frequencies;
  return EqParams(
    presetIndex: presetIndex,
    masterGainDb: 0,
    bands: flatEqBands(freqs),
  );
}

/// Parse EQ v1 notify / characteristic payload (6 bytes per band).
EqParams? parseEqV1Params(List<int> params) {
  if (params.length < 3) return null;

  final presetIndex = params[0];
  final masterGainDb = _readInt16Le(params, 1) / 100.0;
  final bands = <EqBand>[];
  var offset = 3;
  while (offset + 6 <= params.length) {
    final freq = params[offset] | (params[offset + 1] << 8);
    final gainDb = _readInt16Le(params, offset + 2) / 100.0;
    final q = (params[offset + 4] | (params[offset + 5] << 8)) / 100.0;
    bands.add(EqBand(freqHz: freq, gainDb: gainDb, q: q));
    offset += 6;
  }
  if (bands.isEmpty) return null;
  return EqParams(
    presetIndex: presetIndex,
    masterGainDb: masterGainDb,
    bands: bands,
  );
}

/// Which on-air layout an EQ payload uses.
enum EqFormat { v1, v2 }

/// Detects v1 (6 bytes/band) vs v2 (7 bytes/band) from the payload length.
/// Trying v2 first on a v1 payload would silently produce garbage bands.
EqFormat? detectEqFormat(List<int> data, {int? expectedBands}) {
  if (data.length < 3) return null;
  final body = data.length - 3;
  if (expectedBands != null) {
    if (body == expectedBands * 7) return EqFormat.v2;
    if (body == expectedBands * 6) return EqFormat.v1;
  }
  final v2 = body > 0 && body % 7 == 0;
  final v1 = body > 0 && body % 6 == 0;
  if (v2 && !v1) return EqFormat.v2;
  if (v1 && !v2) return EqFormat.v1;
  if (v1 && v2) {
    // e.g. 42 bytes: 6 bands v2 or 7 bands v1. Prefer the plausible one.
    final asV2 = parseEqV2Params(data);
    if (asV2 != null && _plausible(asV2)) return EqFormat.v2;
    return EqFormat.v1;
  }
  return null;
}

bool _plausible(EqParams p) => p.bands.every(
      (b) => b.freqHz >= 10 && b.freqHz <= 24000 && b.gainDb.abs() <= 12.8,
    );

EqParams? parseEqData(List<int> data, {int? expectedBands}) {
  return switch (detectEqFormat(data, expectedBands: expectedBands)) {
    EqFormat.v2 => parseEqV2Params(data),
    EqFormat.v1 => parseEqV1Params(data),
    null => null,
  };
}

/// Parse EQ v2 notify / request-data payload (after opcode byte).
EqParams? parseEqV2Params(List<int> params) {
  if (params.length < 3) return null;

  final presetIndex = params[0];
  final masterGainDb = _readInt16Le(params, 1) / 100.0;
  final bands = <EqBand>[];
  var offset = 3;
  while (offset + 7 <= params.length) {
    final freq = params[offset] | (params[offset + 1] << 8);
    final gainDb = _readInt16Le(params, offset + 2) / 100.0;
    final q = (params[offset + 4] | (params[offset + 5] << 8)) / 100.0;
    bands.add(
      EqBand(
        freqHz: freq,
        gainDb: gainDb,
        q: q,
        bandType: params[offset + 6],
      ),
    );
    offset += 7;
  }

  if (bands.isEmpty) {
    return null;
  }

  return EqParams(
    presetIndex: presetIndex,
    masterGainDb: masterGainDb,
    bands: bands,
  );
}

/// Body bytes for command 0x22 (without 0xFF framing).
List<int> buildEqV2Body(EqParams params, {double gainLimitDb = 12.7}) {
  final out = <int>[params.presetIndex];
  _writeInt16Le(out, (params.masterGainDb * 100).round());
  for (final band in params.bands) {
    _writeUint16Le(out, band.freqHz);
    _writeInt16Le(out, _clampGainCentidb(band.gainDb, gainLimitDb));
    _writeUint16Le(out, (band.q * 100).round());
    out.add(band.bandType);
  }
  return out;
}

String formatFrequency(int hz) {
  if (hz >= 1000) {
    final k = hz / 1000;
    return k == k.roundToDouble() ? '${k.round()}k' : '${k.toStringAsFixed(1)}k';
  }
  return '$hz';
}

/// Body bytes for command 0x20 (v1, 6 bytes per band, no bandType).
List<int> buildEqV1Body(EqParams params, {double gainLimitDb = 12.7}) {
  final out = <int>[params.presetIndex];
  _writeInt16Le(out, (params.masterGainDb * 100).round());
  for (final band in params.bands) {
    _writeUint16Le(out, band.freqHz);
    _writeInt16Le(out, _clampGainCentidb(band.gainDb, gainLimitDb));
    _writeUint16Le(out, (band.q * 100).round());
  }
  return out;
}

/// Payload for a direct write to the EQ characteristic (0000000B):
/// the same layout the characteristic returns on read, without framing.
List<int> buildEqDirectBody(EqParams params, EqFormat format) =>
    format == EqFormat.v1 ? buildEqV1Body(params) : buildEqV2Body(params);

/// Relative weight of the bass control per band frequency (low shelf).
double bassWeight(int freqHz) {
  if (freqHz <= 62) return 1.0;
  if (freqHz <= 125) return 0.75;
  if (freqHz <= 250) return 0.35;
  return 0.0;
}

double _clampDb(double v, double limit) =>
    v.isNaN ? 0 : v.clamp(-limit, limit).toDouble();

/// Applies the bass control on top of the user's band curve. Every band is
/// clamped to the device limit, so no combination can exceed it.
List<EqBand> shapeBands(
  List<EqBand> base, {
  double bassDb = 0,
  double limitDb = 8,
}) {
  final bass = _clampDb(bassDb, limitDb);
  return [
    for (final b in base)
      b.copyWith(
        gainDb: _clampDb(b.gainDb + bass * bassWeight(b.freqHz), limitDb),
      ),
  ];
}

/// Folds a master gain into the bands for devices that ignore master gain.
List<EqBand> foldGainIntoBands(
  List<EqBand> bands,
  double gainDb, {
  double limitDb = 8,
}) =>
    [
      for (final b in bands)
        b.copyWith(gainDb: _clampDb(b.gainDb + gainDb, limitDb)),
    ];

/// True if the device reports the same curve (by frequency) within [tolDb].
bool eqBandsMatch(List<EqBand> want, List<EqBand> got, {double tolDb = 0.6}) {
  if (want.isEmpty || got.length < want.length) return false;
  for (final w in want) {
    final g = got.where((b) => b.freqHz == w.freqHz).toList();
    if (g.isEmpty) return false;
    if ((g.first.gainDb - w.gainDb).abs() > tolDb) return false;
  }
  return true;
}
