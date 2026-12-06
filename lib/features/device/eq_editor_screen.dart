import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';

import '../../core/qcy/eq.dart';
import '../../core/qcy/eq_writer.dart';
import '../../core/qcy/product_features.dart';
import '../../models/session.dart';
import '../../providers/providers.dart';
import '../../services/device_prefs.dart';
import '../../widgets/eq_band_editor.dart';
import '../../widgets/eq_preset_selector.dart';
import '../../widgets/settings_ui.dart';

/// Upper limit for the volume boost. Kept below the band limit on purpose:
/// more gain mostly adds distortion and is hard on hearing.
const double kMaxBoostDb = 6;

class EqEditorScreen extends ConsumerStatefulWidget {
  const EqEditorScreen({super.key});

  @override
  ConsumerState<EqEditorScreen> createState() => _EqEditorScreenState();
}

class _EqEditorScreenState extends ConsumerState<EqEditorScreen> {
  /// The user's own band curve (before bass/boost are applied).
  EqParams? _base;
  double _bass = 0;
  double _boost = 0;

  Timer? _debounce;
  bool _sending = false;
  bool _loadingPreset = false;
  EqWriteResult? _lastResult;

  EqFeature get _eqFeature {
    final vendorId = ref.read(bleControllerProvider).session?.device.vendorId;
    return featuresForVendor(vendorId ?? 0).eq ?? meloBudsProEq;
  }

  double get _limit => _eqFeature.maxDb;

  String? get _deviceId => ref.read(bleControllerProvider).session?.device.id;

  EqParams _deviceParams() {
    final s = ref.read(bleControllerProvider).session?.settings;
    return s?.eqParams ??
        defaultEqParams(
          presetIndex: s?.eqPresetIndex ?? 1,
          frequencies: _eqFeature.frequencies,
        );
  }

  /// What actually goes to the earbuds.
  EqParams _target() {
    final base = _base ?? _deviceParams();
    return base.copyWith(
      masterGainDb: _boost,
      bands: shapeBands(base.bands, bassDb: _bass, limitDb: _limit),
    );
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) => _restore());
  }

  /// Restores bass/boost if the earbuds still use the curve we saved.
  Future<void> _restore() async {
    final device = _deviceParams();
    var base = device;
    var bass = 0.0;
    var boost = 0.0;
    try {
      final id = _deviceId;
      final prefs = await DevicePrefs.load();
      final raw = id == null ? null : prefs.eqTone(id);
      if (raw != null) {
        final j = jsonDecode(raw) as Map<String, dynamic>;
        final savedBase = (j['base'] as List).cast<num>();
        final savedBass = (j['bass'] as num).toDouble();
        final savedBoost = (j['boost'] as num).toDouble();
        if (savedBase.length == device.bands.length) {
          final candidate = device.copyWith(bands: [
            for (var i = 0; i < device.bands.length; i++)
              device.bands[i].copyWith(gainDb: savedBase[i].toDouble()),
          ]);
          final shaped = shapeBands(candidate.bands, bassDb: savedBass, limitDb: _limit);
          final withBoost = foldGainIntoBands(shaped, savedBoost, limitDb: _limit);
          if (eqBandsMatch(shaped, device.bands) || eqBandsMatch(withBoost, device.bands)) {
            base = candidate;
            bass = savedBass;
            boost = savedBoost;
          }
        }
      }
    } catch (_) {
      // Corrupt or old saved data: start from what the earbuds report.
    }
    if (!mounted) return;
    setState(() {
      _base = base;
      _bass = bass.clamp(-_limit, _limit).toDouble();
      _boost = boost.clamp(0, kMaxBoostDb).toDouble();
    });
  }

  Future<void> _saveTone() async {
    final id = _deviceId;
    final base = _base;
    if (id == null || base == null) return;
    try {
      final prefs = await DevicePrefs.load();
      await prefs.setEqTone(
        id,
        jsonEncode({
          'base': [for (final b in base.bands) b.gainDb],
          'bass': _bass,
          'boost': _boost,
        }),
      );
    } catch (_) {}
  }

  @override
  void dispose() {
    _debounce?.cancel();
    super.dispose();
  }

  void _scheduleSend() {
    _debounce?.cancel();
    _debounce = Timer(const Duration(milliseconds: 400), _send);
  }

  Future<void> _send() async {
    if (_loadingPreset) return;
    if (_sending) {
      // A send is running; try again once it is done (latest values win).
      _scheduleSend();
      return;
    }
    setState(() => _sending = true);
    final result = await ref.read(bleControllerProvider).setEqParams(_target());
    if (!mounted) return;
    setState(() {
      _sending = false;
      if (result.status != EqWriteStatus.superseded) _lastResult = result;
    });
    if (result.ok) await _saveTone();
  }

  Future<void> _selectPreset(int index) async {
    if (_loadingPreset) return;
    _debounce?.cancel();
    setState(() => _loadingPreset = true);
    final params = await ref.read(bleControllerProvider).applyEqPreset(index);
    if (!mounted) return;
    final status = ref.read(bleControllerProvider).lastEqStatus;
    setState(() {
      _loadingPreset = false;
      if (params != null) _base = params;
      _lastResult = status == null ? null : EqWriteResult(status);
    });
    // Keep the user's bass/boost on top of the new preset.
    if (params != null && (_bass != 0 || _boost != 0)) _scheduleSend();
  }

  void _updateBand(int index, double gainDb) {
    if (_loadingPreset) return;
    final current = _base ?? _deviceParams();
    final bands = [...current.bands];
    bands[index] = bands[index].copyWith(gainDb: gainDb);
    setState(() => _base = current.copyWith(bands: bands));
    _scheduleSend();
  }

  void _resetFlat() {
    if (_loadingPreset) return;
    final current = _base ?? _deviceParams();
    setState(() {
      _base = current.copyWith(
        masterGainDb: 0,
        bands: flatEqBands(_eqFeature.frequencies),
      );
      _bass = 0;
      _boost = 0;
    });
    _scheduleSend();
  }

  Widget _status(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final r = _lastResult;
    late final IconData icon;
    late final Color color;
    late final String text;
    if (_sending || _loadingPreset) {
      icon = Icons.sync;
      color = scheme.onSurfaceVariant;
      text = 'Sending to earbuds…';
    } else if (r == null) {
      return const SizedBox.shrink();
    } else {
      switch (r.status) {
        case EqWriteStatus.confirmed:
          icon = Icons.check_circle;
          color = Colors.green;
          text = r.gainFolded
              ? 'Confirmed by earbuds (boost applied via bands)'
              : 'Confirmed by earbuds';
        case EqWriteStatus.sentUnconfirmed:
          icon = Icons.info_outline;
          color = scheme.onSurfaceVariant;
          text = 'Sent — earbuds cannot report EQ, listen to check';
        case EqWriteStatus.rejected:
          icon = Icons.error_outline;
          color = scheme.error;
          text = 'Earbuds did not accept the EQ. Previous sound kept.';
        case EqWriteStatus.superseded:
          return const SizedBox.shrink();
      }
    }
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Row(
        children: [
          Icon(icon, size: 18, color: color),
          const SizedBox(width: 8),
          Expanded(child: Text(text, style: TextStyle(color: color))),
        ],
      ),
    );
  }

  Widget _toneSlider({
    required String label,
    required String hint,
    required double value,
    required double min,
    required double max,
    required bool enabled,
    required ValueChanged<double> onChanged,
  }) {
    final text = '${value >= 0 ? '+' : ''}${value.toStringAsFixed(1)} dB';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Text(label, style: Theme.of(context).textTheme.titleMedium),
            const Spacer(),
            Text(text, style: Theme.of(context).textTheme.labelLarge),
          ],
        ),
        Text(hint, style: Theme.of(context).textTheme.bodySmall),
        Slider(
          value: value.clamp(min, max).toDouble(),
          min: min,
          max: max,
          divisions: ((max - min) * 2).round(),
          onChanged: enabled ? onChanged : null,
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final session = ref.watch(bleControllerProvider).session;
    final interactive =
        session?.phase == ConnectionPhase.connected && !session!.isBusy;
    final busy = _loadingPreset;
    final base = _base ?? _deviceParams();
    final features = featuresForVendor(session?.device.vendorId ?? 0);
    final selectedPreset = session?.settings.eqPresetIndex ?? base.presetIndex;

    return Scaffold(
      appBar: AppBar(
        title: const Text('Equalizer'),
        leading: IconButton(
          icon: const Icon(Icons.arrow_back),
          onPressed: () => context.pop(),
        ),
        actions: [
          if (_sending || busy)
            const Padding(
              padding: EdgeInsets.all(16),
              child: SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          _status(context),
          const SectionHeader(
            title: 'Presets',
            subtitle: 'Switch preset to load its curve into the bands below.',
          ),
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: EqPresetSelector(
                presets: features.eqPresets,
                selectedIndex: selectedPreset,
                enabled: interactive && !busy,
                onSelected: _selectPreset,
              ),
            ),
          ),
          const SizedBox(height: 20),
          const SectionHeader(
            title: 'Sound',
            subtitle: 'Quick controls on top of the band curve.',
          ),
          Card(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(16, 16, 16, 8),
              child: Column(
                children: [
                  _toneSlider(
                    label: 'Bass',
                    hint: 'Low frequencies (31–250 Hz)',
                    value: _bass,
                    min: -_limit,
                    max: _limit,
                    enabled: interactive && !busy,
                    onChanged: (v) {
                      setState(() => _bass = v);
                      _scheduleSend();
                    },
                  ),
                  const Divider(),
                  _toneSlider(
                    label: 'Boost',
                    hint: 'Extra loudness. High values can distort — protect your hearing.',
                    value: _boost,
                    min: 0,
                    max: kMaxBoostDb,
                    enabled: interactive && !busy,
                    onChanged: (v) {
                      setState(() => _boost = v);
                      _scheduleSend();
                    },
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 20),
          SectionHeader(
            title: 'Band levels',
            subtitle:
                '±${_limit.toStringAsFixed(0)} dB per band. Drag sliders to customize.',
          ),
          Card(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(8, 8, 8, 16),
              child: EqBandEditor(
                bands: base.bands,
                minDb: _eqFeature.minDb,
                maxDb: _limit,
                enabled: interactive && !busy,
                horizontal: true,
                onBandChanged: _updateBand,
                onReset: _resetFlat,
              ),
            ),
          ),
        ],
      ),
    );
  }
}
