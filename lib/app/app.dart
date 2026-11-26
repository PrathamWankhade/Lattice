import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_svg/flutter_svg.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:onebit/app/router.dart';
import 'package:onebit/app/router_notifier.dart';
import 'package:onebit/core/logging/app_logger.dart';
import 'package:onebit/core/theme/app_theme.dart';
import 'package:onebit/core/version/app_version.dart';
import 'package:onebit/data/database/app_database.dart';
import 'package:onebit/data/preferences/onboarding_repository.dart';
import 'package:onebit/features/ble/advertising_supervisor.dart';
import 'package:onebit/features/ble/auto_connect.dart';
import 'package:onebit/features/ble/ble_lifecycle_observer.dart';
import 'package:onebit/features/ble/ble_providers.dart';
import 'package:onebit/features/identity/identity_providers.dart';
import 'package:onebit/features/peer_registry/peer_connection_providers.dart';
import 'package:onebit/features/protocol/message_transport.dart';
import 'package:onebit/features/message/application/message_relay_service.dart';
import 'package:onebit/features/message/providers/message_providers.dart';
import 'package:onebit/features/settings/application/app_update_watcher.dart';
import 'package:onebit/features/settings/data/settings_repository.dart';
import 'package:onebit/features/settings/data/settings_providers.dart';
import 'package:onebit/features/routing/providers/routing_providers.dart';
import 'package:shared_preferences/shared_preferences.dart';

final databaseProvider = Provider<AppDatabase>((ref) {
  final db = AppDatabase();
  ref.onDispose(() => db.close());
  return db;
});

final sharedPreferencesProvider = FutureProvider<SharedPreferences>(
  (ref) => SharedPreferences.getInstance(),
);

final settingsRepositoryInitProvider = FutureProvider<SettingsRepository>(
  (ref) async {
    final prefs = await ref.watch(sharedPreferencesProvider.future);
    return SettingsRepository(prefs);
  },
);

final onboardingRepositoryProvider = FutureProvider<OnboardingRepository>(
  (ref) async {
    final prefs = await ref.watch(sharedPreferencesProvider.future);
    return OnboardingRepository(prefs);
  },
);

final routerNotifierProvider = FutureProvider<RouterNotifier>(
  (ref) async {
    final repo = await ref.watch(onboardingRepositoryProvider.future);

    // The preferences flag caches "onboarding finished"; the identity row
    // is the fact behind it. They are written separately and can drift —
    // a restored preferences backup without the database is exactly how a
    // phone ends up on "No identity found" with no way back to onboarding.
    // Reconcile before the router is built so the first screen is right.
    var hasIdentity = repo.isComplete;
    try {
      hasIdentity =
          await ref.watch(databaseProvider).getLocalIdentity() != null;
    } catch (e) {
      // A database that cannot answer is not proof the identity is gone.
      // Leave the flag as it is and let the app surface the real error
      // rather than silently sending a working install back to onboarding.
      AppLogger.error('Startup identity check failed', e);
    }
    await repo.reconcile(hasIdentity: hasIdentity);

    return RouterNotifier(repo);
  },
);

final routerProvider = FutureProvider<GoRouter>(
  (ref) async {
    final notifier = await ref.watch(routerNotifierProvider.future);
    return createRouter(notifier);
  },
);

final bleAutoConnectProvider = Provider<AutoConnectCoordinator>((ref) {
  final coordinator = AutoConnectCoordinator(
    bleService: ref.watch(bleServiceProvider),
    resolver: ref.watch(bleIdentityResolverProvider),
    manager: ref.watch(peerConnectionManagerProvider),
    transport: ref.watch(messageTransportProvider),
  );
  coordinator.start();
  ref.onDispose(coordinator.stop);
  return coordinator;
});

/// App-scoped relay service for multi-hop message forwarding.
final messageRelayServiceProvider = Provider<MessageRelayService?>((ref) {
  final transmissionService = ref.watch(messageTransmissionServiceProvider);
  if (transmissionService == null) return null;
  final localPeerId = ref.watch(localPeerIdForMessageProvider);
  final relay = MessageRelayService(
    localPeerId: localPeerId,
    transmissionService: transmissionService,
    forwardingAllowed: () {
      try {
        return ref.read(settingsRelayEnabledProvider);
      } catch (_) {
        return true;
      }
    },
  );
  // I9.11.b — a transient forward failure is held and retried on a
  // backoff; the heartbeat lives exactly as long as the provider.
  relay.startRetrying();
  ref.onDispose(relay.stopRetrying);
  return relay;
});

/// App-scoped message transport bridging DB ↔ BLE.
///
/// Also hands the transport the routing/identity lookups it needs to
/// decide between a mesh send and a direct one, plus the two events that
/// tell its outbox that a message stuck waiting may have a next hop now.
final messageTransportProvider = Provider<MessageTransport>((ref) {
  final bleService = ref.watch(bleServiceProvider);
  final db = ref.watch(databaseProvider);
  final relayService = ref.watch(messageRelayServiceProvider);
  final localPeerId = ref.watch(localPeerIdForMessageProvider);
  final transmissionService = ref.watch(messageTransmissionServiceProvider);
  final routingTable = ref.watch(routingTableProvider);
  final connectionManager = ref.watch(peerConnectionManagerProvider);
  final resolver = ref.watch(bleIdentityResolverProvider);
  final meshRouter = ref.watch(meshRouterProvider);

  // Encryption material comes from the identity, not the transport:
  // the seed never leaves IdentityService except through these two
  // closures, and both throw while no identity is loaded — which the
  // transport reads as "send plaintext".
  final identityService = ref.watch(identityServiceProvider);

  final transport = MessageTransport(
    bleService: bleService,
    database: db,
    relayService: relayService,
    localPeerId: localPeerId,
    identityForDevice: (deviceId) => resolver.deviceToPeerId[deviceId],
    deviceForPeer: connectionManager.deviceForPeer,
    routeLookup: routingTable.bestRoute,
    transmissionService: transmissionService,
    routeEvents: meshRouter.routesChanged,
    connectionEvents: connectionManager.connectionStream,
    localKeyAgreement: identityService.keyAgreementKeyPair,
    localSign: identityService.signBytes,
    // First-contact identity exchange: when a peer's full public identity
    // lands on the link, persist it and bind the address to the peer key.
    identityService: identityService,
    onPeerIdentityLearned: (deviceId, peerIdentityIdHex) {
      final learned = resolver.trackAssociation(deviceId, peerIdentityIdHex);
      if (learned != null) {
        // Promote the provisional device-keyed connection record to the
        // real identity-keyed one so the mesh sees the new neighbour.
        connectionManager.refresh();
      }
    },
    // Receipts leak activity, so stealth mode and the receipts switch
    // both silence them. Read lazily and guarded for settings-less tests.
    receiptsAllowed: () {
      try {
        return !ref.read(settingsStealthEnabledProvider) &&
            ref.read(settingsReadReceiptsEnabledProvider);
      } catch (_) {
        return true;
      }
    },
  );
  transport.startListening();
  ref.onDispose(() => transport.dispose());
  return transport;
});

class OneBitApp extends ConsumerWidget {
  const OneBitApp({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final routerAsync = ref.watch(routerProvider);
    final settingsAsync = ref.watch(settingsRepositoryInitProvider);

    return routerAsync.when(
      loading: () => MaterialApp(
        home: Scaffold(
          body: Center(
            child: SvgPicture.asset(
              'assets/icons/OneBitLogo.svg',
              width: 160,
              height: 160,
            ),
          ),
        ),
      ),
      error: (e, _) => MaterialApp(
        home: Scaffold(body: Center(child: Text('Error: $e'))),
      ),
      data: (router) => settingsAsync.when(
        loading: () => MaterialApp(
          home: Scaffold(
            body: Center(
              child: SvgPicture.asset(
                'assets/icons/OneBitLogo.svg',
                width: 80,
                height: 80,
              ),
            ),
          ),
        ),
        error: (e, _) => MaterialApp(
          home: Scaffold(body: Center(child: Text('Error: $e'))),
        ),
        data: (settingsRepo) => ProviderScope(
          overrides: [
            settingsRepositoryProvider.overrideWithValue(settingsRepo),
          ],
          child: _OneBitAppBody(
            router: router,
            settingsRepo: settingsRepo,
          ),
        ),
      ),
    );
  }
}

class _OneBitAppBody extends ConsumerStatefulWidget {
  const _OneBitAppBody({required this.router, required this.settingsRepo});

  final GoRouter router;
  final SettingsRepository settingsRepo;

  @override
  ConsumerState<_OneBitAppBody> createState() => _OneBitAppBodyState();
}

class _OneBitAppBodyState extends ConsumerState<_OneBitAppBody> {
  /// Shared with the [MaterialApp] below so the automatic update check can
  /// raise a SnackBar without a context from the wrong side of the router.
  final GlobalKey<ScaffoldMessengerState> _scaffoldMessengerKey =
      GlobalKey<ScaffoldMessengerState>();

  /// Periodically expires messages past the disappearing-messages lifetime.
  Timer? _expiryTimer;

  @override
  void initState() {
    super.initState();
    // Fire and forget: nothing awaits the platform's version, so a slow or
    // missing plugin cannot hold up the first frame. Screens render the
    // pubspec fallback meanwhile, and the automatic check below awaits it
    // properly before comparing anything.
    AppVersion.load();

    _sweepExpired();
    _expiryTimer = Timer.periodic(
      const Duration(minutes: 10),
      (_) => _sweepExpired(),
    );
  }

  @override
  void dispose() {
    _expiryTimer?.cancel();
    super.dispose();
  }

  /// Delete messages older than the disappearing-messages lifetime.
  ///
  /// Fire-and-forget: a missing settings repo or a cold database must
  /// never surface as a thrown error during a timer tick.
  Future<void> _sweepExpired() async {
    try {
      final hours = ref.read(settingsRepositoryProvider).disappearingHours;
      if (hours <= 0) return;
      await ref
          .read(databaseProvider)
          .expireMessagesOlderThan(Duration(hours: hours));
    } catch (_) {
      // Settings or database not ready yet — nothing to expire this tick.
    }
  }

  @override
  Widget build(BuildContext context) {
    ref.watch(bleLifecycleObserverProvider);
    // Keeps the radio on the air under "Advertise continuously", gated on
    // stealth, discovery, the radio and the identity — without the Nearby
    // screen open.
    ref.watch(advertisingSupervisorProvider);
    // Lazy providers are never built until something watches them.
    // The mesh only routes if this is held alive for the app's life.
    ref.watch(meshRouterProvider);
    // Auto-connects to discovered OneBit peers and runs the first-contact
    // identity exchange. Must be held app-scoped for the life of the app.
    ref.watch(bleAutoConnectProvider);

    return AppUpdateWatcher(
      scaffoldMessengerKey: _scaffoldMessengerKey,
      onOpenUpdate: () => widget.router.push('/settings/update'),
      child: MaterialApp.router(
        title: 'OneBit',
        debugShowCheckedModeBanner: false,
        scaffoldMessengerKey: _scaffoldMessengerKey,
        theme: AppTheme.light(),
        darkTheme: AppTheme.light(),
        // One theme, one brightness: every screen paints from the
        // AppTheme palette rather than from the ColorScheme, so a dark
        // MaterialApp above light-painted screens would put dark text on
        // a dark surface. The palette is the theme now.
        themeMode: ThemeMode.light,
        routerConfig: widget.router,
      ),
    );
  }
}
