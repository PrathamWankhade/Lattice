import 'dart:async';

import 'package:onebit/core/logging/app_logger.dart';
import 'package:onebit/features/ble/ble_service.dart';
import 'package:onebit/features/ble/ble_state.dart';
import 'package:onebit/features/identity/identity_association_resolver.dart';
import 'package:onebit/features/peer_registry/peer_connection_manager.dart';
import 'package:onebit/features/protocol/message_transport.dart';

/// Automatically connects to discovered OneBit peers and runs the
/// first-contact identity exchange.
///
/// Discovery resolves through the [IdentityAssociationResolver]; whatever
/// status that produces for a OneBit advertisement — unknown identity,
/// known peer — is enough to justify an automatic connection attempt.
/// The exchange that follows is what turns an anonymous BLE neighbour
/// into a peer we can actually talk to.
///
/// Bounded: one attempt per device per [_cooldown], skipped while the
/// link is already up, and abandoned when the device leaves the resolved
/// set.
class AutoConnectCoordinator {
  AutoConnectCoordinator({
    required this._bleService,
    required this._resolver,
    required this._manager,
    required this._transport,
  });

  final BleService _bleService;
  final IdentityAssociationResolver _resolver;
  final PeerConnectionManager _manager;
  final MessageTransport _transport;

  StreamSubscription<ResolvedBleDevice>? _sub;

  /// Last attempt timestamp per device address.
  final Map<String, DateTime> _lastAttemptAt = {};

  /// Minimum spacing between attempts for one device.
  static const Duration cooldown = Duration(seconds: 8);

  /// How long to wait for the link to come up before giving up on it.
  static const Duration connectTimeout = Duration(seconds: 20);

  /// Start listening for resolvable OneBit devices to auto-connect.
  void start() {
    _sub?.cancel();
    _sub = _resolver.resolvedStream.listen(
      _onResolved,
      onError: (Object e) =>
          AppLogger.error('AutoConnect: resolution stream error', e),
      onDone: () {
        // The resolver lives app-scoped; a done stream means it went away.
        _sub = null;
      },
    );
  }

  /// Stop listening (tests / teardown).
  void stop() {
    _sub?.cancel();
    _sub = null;
  }

  void dispose() => stop();

  Future<void> _onResolved(ResolvedBleDevice resolved) async {
    if (resolved.status == BlePeerStatus.selfIdentity ||
        resolved.status == BlePeerStatus.noIdentity) {
      return;
    }

    final deviceId = resolved.device.deviceId;
    final now = DateTime.now();
    final last = _lastAttemptAt[deviceId];
    if (last != null && now.difference(last) < cooldown) return;
    _lastAttemptAt[deviceId] = now;

    final existing = _bleService.current.connectionFor(deviceId);
    if (existing?.isConnected == true ||
        existing?.state == BleConnectionState.connecting) {
      return;
    }

    try {
      final delivered = await _manager.connectDevice(deviceId);
      if (delivered == null) return;

      final ready = await _waitForReadyLink(deviceId);
      if (!ready) {
        AppLogger.info('AutoConnect: gave up on $deviceId (timeout)');
        return;
      }

      final outcome = await _transport.sendIdentity(peerDeviceId: deviceId);
      AppLogger.info(
        'AutoConnect: identity exchange with $deviceId → ${outcome.name}',
      );
    } catch (e) {
      AppLogger.warning('AutoConnect: connect attempt for $deviceId failed: $e');
    }
  }

  /// Wait for [deviceId]'s link to carry attributes a write can actually
  /// be dispatched against.
  ///
  /// Watches the BLE state stream so a link that comes up in a few
  /// milliseconds is not held back by a polling cadence, and returns as
  /// soon as the readiness predicate holds. Bounded by [connectTimeout]:
  /// when it expires the caller drops the neighbour instead of holding a
  /// slot on a link that never became usable.
  Future<bool> _waitForReadyLink(String deviceId) async {
    if (_bleService.current.connectionFor(deviceId)?.isConnected ?? false) {
      return true;
    }

    final completer = Completer<bool>();
    final subscription = _bleService.stateStream.listen(
      (state) {
        if (completer.isCompleted) return;
        if (state.connectionFor(deviceId)?.isConnected ?? false) {
          completer.complete(true);
        }
      },
      onError: (Object _) {
        if (!completer.isCompleted) completer.complete(false);
      },
    );

    // Safety net: the BLE state stream only re-emits when something
    // actually changes, and a snapshot taken before a mid-flight event
    // would otherwise never be rechecked once the listener is attached.
    final timer = Timer.periodic(
      const Duration(milliseconds: 50),
      (_) {
        if (completer.isCompleted) return;
        if (_bleService.current.connectionFor(deviceId)?.isConnected ?? false) {
          completer.complete(true);
        }
      },
    );
    await Future.any<void>([
      completer.future,
      Future<void>.delayed(connectTimeout),
    ]);
    timer.cancel();
    await subscription.cancel();
    if (!completer.isCompleted) {
      completer.complete(false);
    }
    return completer.future;
  }

  @override
  String toString() => 'AutoConnectCoordinator';
}
