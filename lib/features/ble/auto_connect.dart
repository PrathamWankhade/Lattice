import 'dart:async';

import 'package:onebit/core/logging/app_logger.dart';
import 'package:onebit/features/ble/ble_service.dart';
import 'package:onebit/features/ble/ble_state.dart';
import 'package:onebit/features/identity/identity_association_resolver.dart';
import 'package:onebit/features/peer_registry/peer_connection_manager.dart';
import 'package:onebit/features/peer_registry/peer_lifecycle_state.dart';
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
    if (existing?.state == BleConnectionState.connected ||
        existing?.state == BleConnectionState.connecting) {
      return;
    }

    try {
      final delivered = await _manager.connectDevice(deviceId);
      if (delivered == null) return;

      final connected = await _waitForConnection(_manager, deviceId);
      if (!connected) {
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

  Future<bool> _waitForConnection(
    PeerConnectionManager manager,
    String deviceId,
  ) async {
    final deadline = DateTime.now().add(connectTimeout);
    while (DateTime.now().isBefore(deadline)) {
      if (manager.lifecycleStateFor(deviceId) ==
          PeerLifecycleState.connected) {
        return true;
      }
      await Future.delayed(const Duration(milliseconds: 100));
    }
    return false;
  }

  @override
  String toString() => 'AutoConnectCoordinator';
}
