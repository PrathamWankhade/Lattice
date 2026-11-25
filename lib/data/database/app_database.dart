import 'dart:io';

import 'package:drift/drift.dart';
import 'package:drift/native.dart';
import 'package:onebit/core/logging/app_logger.dart';
import 'package:onebit/data/database/identity_key_migration.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';

part 'app_database.g.dart';

class Settings extends Table {
  TextColumn get key => text()();
  TextColumn get value => text()();

  @override
  Set<Column> get primaryKey => {key};
}

class Conversations extends Table {
  IntColumn get id => integer().autoIncrement()();
  TextColumn get title => text()();
  TextColumn get peerDeviceId => text().nullable()();
  DateTimeColumn get createdAt => dateTime()();
  DateTimeColumn get updatedAt => dateTime()();
}

class Messages extends Table {
  IntColumn get id => integer().autoIncrement()();
  IntColumn get conversationId => integer().references(Conversations, #id)();
  TextColumn get content => text()();
  TextColumn get status => text().withDefault(const Constant('local'))();
  TextColumn get externalMessageId => text().nullable()();
  DateTimeColumn get createdAt => dateTime()();

  /// Whether the local user has opened this message.
  ///
  /// Inbound rows are born unread and cleared when the conversation is
  /// opened. Outbound ones are born read — a badge for your own message
  /// would be nonsense — and the count only ever looks at inbound rows,
  /// so the default is what keeps existing history from lighting up the
  /// badge the moment the column arrives.
  IntColumn get isRead => integer().withDefault(const Constant(1))();

  /// Whether the content traveled encrypted.
  ///
  /// The lock in the thread reads this, never a promise: history from
  /// before encryption existed lands as 0, and a row becomes 1 only on
  /// the exact path that encrypted (outbound) or decrypted (inbound)
  /// its bytes.
  IntColumn get isEncrypted => integer().withDefault(const Constant(0))();
}

/// Peer identities discovered via BLE or QR.
class PeerIdentities extends Table {
  IntColumn get id => integer().autoIncrement()();
  TextColumn get identityId => text().nullable().unique()();
  TextColumn get publicKey => text().nullable()();
  TextColumn get displayName => text()();
  TextColumn get about => text().nullable()();
  DateTimeColumn get createdAt => dateTime()();
  DateTimeColumn get lastSeenAt => dateTime().nullable()();
  TextColumn get keyAgreementPublicKey => text().nullable()();

  // ── Trust persistence (I6.8) ──

  /// Persisted trust state: unknown, verified, trusted, revoked.
  TextColumn get trustState => text().withDefault(const Constant('unknown'))();

  /// When the peer's identity was verified.
  DateTimeColumn get verifiedAt => dateTime().nullable()();

  /// How the peer's identity was verified (qrScan, fingerprintComparison, pairingProtocol).
  TextColumn get verificationMethod => text().nullable()();

  /// When the peer was explicitly trusted.
  DateTimeColumn get trustedAt => dateTime().nullable()();

  // ── Identity change detection (I6.10) ──

  /// Last BLE address (MAC) seen for this peer identity.
  ///
  /// Used to detect when a known BLE device presents a different
  /// cryptographic identity (identity change detection).
  TextColumn get lastSeenBleAddress => text().nullable()();
}

/// Local metadata about our own identity (single row, always id=1).
class LocalIdentity extends Table {
  IntColumn get id => integer()();
  TextColumn get identityId => text().nullable()();
  TextColumn get displayName => text()();
  TextColumn get about => text().nullable()();
  DateTimeColumn get createdAt => dateTime()();
  TextColumn get publicKey => text().nullable()();

  @override
  Set<Column> get primaryKey => {id};
}

/// Wire ids this device has already accepted, independent of the
/// messages they arrived in (I9.12.a).
///
/// The messages table used to be the only memory of a duplicate, so
/// a row that TTL-expired took its id's history with it: the same
/// envelope arriving after that read as new mail all over again.
/// These rows outlive the messages they mark. [seq] orders them by
/// arrival, and [seenMessageIds] sheds the oldest first when the set
/// outgrows its bound — the oldest ids are the least likely to still
/// be in flight anywhere.
class SeenMessageIds extends Table {
  IntColumn get seq => integer().autoIncrement()();

  /// The external message id, as it appeared on the wire.
  TextColumn get externalMessageId => text().unique()();

  /// When this device first accepted the id.
  DateTimeColumn get seenAt => dateTime()();
}

@DriftDatabase(
  tables: [
    Settings,
    Conversations,
    Messages,
    PeerIdentities,
    LocalIdentity,
    SeenMessageIds,
  ],
)
class AppDatabase extends _$AppDatabase {
  AppDatabase() : seenIdsCap = defaultMaxSeenIds, super(_openConnection());

  AppDatabase.test(
    DatabaseConnection super.e, {
    this.seenIdsCap = defaultMaxSeenIds,
  });

  /// How many wire ids the seen-set remembers (I9.12.a).
  ///
  /// Bounded because a replay is only plausible while the original is
  /// plausibly still travelling: a few thousand recent ids is years of
  /// traffic at this app's pace, and the rows are a couple of dozen
  /// bytes each.
  static const int defaultMaxSeenIds = 4096;

  /// The bound this instance enforces on the seen-set; tests shrink it.
  final int seenIdsCap;

  @override
  int get schemaVersion => 15;

  @override
  MigrationStrategy get migration => MigrationStrategy(
        onCreate: (m) async {
          AppLogger.info('Creating database schema v$schemaVersion');
          await m.createAll();
          // A database created at this schema never stores the Ed25519
          // private seed, so the migration marker is true from birth:
          // every 64-hex value written here is a public key. Without
          // this, a fresh install would look identical to a pre-v13 one
          // in the settings table, and any later code gated on the
          // marker would treat a public key as a seed and derive from it
          // — silently replacing an identity with one nobody holds.
          await markIdentityKeyShapePublicFrom(this);
        },
        onUpgrade: (m, from, to) async {
          AppLogger.info('Upgrading database from v$from to v$to');
          if (from < 2) {
            await m.createTable(conversations);
            await m.createTable(messages);
          }
          if (from < 3) {
            await m.addColumn(conversations, conversations.peerDeviceId);
            await m.addColumn(messages, messages.externalMessageId);
          }
          if (from < 4) {
            // Previous identity tables (will be dropped in v5)
            // This migration path is for existing v3 databases
          }
          if (from < 5) {
            // Drop old identity tables if they exist
            await m.deleteTable('identities');
            await m.deleteTable('ownIdentityMetadata');
            // Create new identity tables
            await m.createTable(peerIdentities);
            await m.createTable(localIdentity);
          }
          if (from < 6) {
            // Add publicKey column to localIdentity (may already exist
            // if the table was created in v5 with the current schema)
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('local_identity') WHERE name='public_key'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await m.addColumn(localIdentity, localIdentity.publicKey);
            }
          }
          if (from < 7) {
            // Add publicKey column to peerIdentities (may already exist
            // if the table was created in v5 with the current schema)
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('peer_identities') WHERE name='public_key'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await m.addColumn(peerIdentities, peerIdentities.publicKey);
            }
          }
          if (from < 8) {
            // Add keyAgreementPublicKey column to peerIdentities
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('peer_identities') WHERE name='key_agreement_public_key'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await m.addColumn(
                peerIdentities,
                peerIdentities.keyAgreementPublicKey,
              );
            }
          }
          if (from < 9) {
            // Add trust persistence columns to peerIdentities
            for (final col in [
              ('trust_state', "TEXT DEFAULT 'unknown'"),
              ('verified_at', 'DATETIME'),
              ('verification_method', 'TEXT'),
              ('trusted_at', 'DATETIME'),
            ]) {
              final hasCol = await customSelect(
                "SELECT 1 FROM pragma_table_info('peer_identities') WHERE name='${col.$1}'",
              ).getSingleOrNull();
              if (hasCol == null) {
                await customStatement(
                  'ALTER TABLE peer_identities ADD COLUMN ${col.$1} ${col.$2}',
                );
              }
            }
          }
          if (from < 10) {
            // Add lastSeenBleAddress column for identity change detection
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('peer_identities') WHERE name='last_seen_ble_address'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await customStatement(
                'ALTER TABLE peer_identities ADD COLUMN last_seen_ble_address TEXT',
              );
            }
          }
          if (from < 11) {
            // Add about/bio column to both identity tables
            for (final table in ['local_identity', 'peer_identities']) {
              final hasCol = await customSelect(
                "SELECT 1 FROM pragma_table_info('$table') WHERE name='about'",
              ).getSingleOrNull();
              if (hasCol == null) {
                await customStatement(
                  'ALTER TABLE $table ADD COLUMN about TEXT',
                );
              }
            }
          }
          if (from < 12) {
            // Read receipts. Existing rows land as read so that history
            // does not arrive dressed as unread the first time this
            // version opens the app.
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('messages') WHERE name='is_read'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await customStatement(
                'ALTER TABLE messages ADD COLUMN is_read INTEGER '
                'NOT NULL DEFAULT 1',
              );
            }
          }
          if (from < 13) {
            // Identity key shape. Earlier builds hex-encoded the Ed25519
            // private seed into identity_id/public_key; rewrite those to
            // the public keys they correspond to so the secret stops
            // being stored — and broadcast — as the identity.
            await migrateIdentityIdsToPublicKeys(this);
          }
          if (from < 14) {
            // Encryption flags. Everything stored before this version
            // traveled as plaintext, so existing rows land as 0 and only
            // rows that actually pass through encryption read 1.
            final hasCol = await customSelect(
              "SELECT 1 FROM pragma_table_info('messages') WHERE name='is_encrypted'",
            ).getSingleOrNull();
            if (hasCol == null) {
              await customStatement(
                'ALTER TABLE messages ADD COLUMN is_encrypted INTEGER '
                'NOT NULL DEFAULT 0',
              );
            }
          }
          if (from < 15) {
            // I9.12.a — the seen-set. Rows accepted before this version
            // have no sightings recorded, so a replay of one of those
            // ids still finds its message row (if the row survives) and
            // dedups as it always did; the set only protects what it
            // has seen arrive from here on.
            await m.createTable(seenMessageIds);
          }
        },
        beforeOpen: (details) async {
          AppLogger.info(
            'Database opened, created=${details.wasCreated}',
          );
        },
      );

  // ── Conversation operations ──

  Stream<List<Conversation>> watchConversations() {
    final query = select(conversations)
      ..orderBy([(t) => OrderingTerm.desc(t.updatedAt)]);
    return query.watch();
  }

  Future<Conversation?> getConversation(int id) {
    return (select(conversations)..where((t) => t.id.equals(id)))
        .getSingleOrNull();
  }

  Future<int> createConversation(String title) {
    final now = DateTime.now();
    return into(conversations).insert(
      ConversationsCompanion.insert(
        title: title,
        createdAt: now,
        updatedAt: now,
      ),
    );
  }

  Future<bool> updateConversation(ConversationsCompanion entry) {
    return update(conversations).replace(entry);
  }

  Future<int> deleteConversation(int id) async {
    // Delete messages first to avoid foreign key constraint violations.
    await (delete(messages)..where((t) => t.conversationId.equals(id))).go();
    return (delete(conversations)..where((t) => t.id.equals(id))).go();
  }

  // ── Message operations ──

  Stream<List<Message>> watchMessages(int conversationId) {
    final query = select(messages)
      ..where((t) => t.conversationId.equals(conversationId))
      ..orderBy([(t) => OrderingTerm.asc(t.createdAt)]);
    return query.watch();
  }

  Future<List<Message>> getMessages(int conversationId) {
    return (select(messages)
          ..where((t) => t.conversationId.equals(conversationId))
          ..orderBy([(t) => OrderingTerm.asc(t.createdAt)]))
        .get();
  }

  Future<int> insertMessage({
    required int conversationId,
    required String content,
    String? status,
  }) async {
    final id = await into(messages).insert(
      MessagesCompanion.insert(
        conversationId: conversationId,
        content: content,
        status: status == null ? const Value.absent() : Value(status),
        createdAt: DateTime.now(),
      ),
    );
    await (update(conversations)..where((t) => t.id.equals(conversationId)))
        .write(ConversationsCompanion(
      updatedAt: Value(DateTime.now()),
    ));
    return id;
  }

  Future<int> deleteMessages(int conversationId) {
    return (delete(messages)
          ..where((t) => t.conversationId.equals(conversationId)))
        .go();
  }

  /// Delete every message created before [cutoff], across all chats.
  ///
  /// The engine of disappearing messages: each device expires what it
  /// holds under its own lifetime setting, so no protocol change carries
  /// a TTL and the two ends need not agree. Returns how many rows went.
  Future<int> deleteMessagesCreatedBefore(DateTime cutoff) {
    return (delete(messages)
          ..where((t) => t.createdAt.isSmallerThanValue(cutoff)))
        .go();
  }

  /// Expire messages older than [olderThan]. No-op for a zero or negative
  /// duration (lifetime turned off).
  Future<int> expireMessagesOlderThan(Duration olderThan) async {
    if (olderThan <= Duration.zero) return 0;
    return deleteMessagesCreatedBefore(DateTime.now().subtract(olderThan));
  }

  /// What the conversation list needs per row: the newest message's
  /// text and how many inbound messages nobody has opened yet.
  ///
  /// One query rather than one per row, so a hundred chats do not turn
  /// into two hundred round trips. Attachment slices are machinery, not
  /// mail, so the preview looks past them at the newest human row.
  Stream<Map<int, ({String preview, int unread})>>
      watchConversationDigests() {
    return customSelect(
      '''
      SELECT c.id AS conversation_id,
             (SELECT m.content FROM messages m
               WHERE m.conversation_id = c.id
                 AND m.content NOT LIKE '[seg:%'
               ORDER BY m.id DESC LIMIT 1) AS preview,
             (SELECT COUNT(*) FROM messages m
               WHERE m.conversation_id = c.id
                 AND m.is_read = 0 AND m.status = 'received') AS unread
      FROM conversations c
      ''',
      readsFrom: {conversations, messages},
    ).watch().map((rows) {
      return {
        for (final row in rows)
          row.read<int>('conversation_id'): (
            preview: row.readNullable<String>('preview') ?? '',
            unread: row.read<int>('unread'),
          ),
      };
    });
  }

  /// Clear the unread flag on every message in [conversationId].
  Future<void> markConversationRead(int conversationId) {
    return (update(messages)
          ..where((t) =>
              t.conversationId.equals(conversationId) & t.isRead.equals(0)))
        .write(const MessagesCompanion(isRead: Value(1)));
  }

  /// Clear the unread flag everywhere — the answer to "Mark all read",
  /// which used to be a menu item wired to nothing.
  Future<void> markAllConversationsRead() {
    return (update(messages)..where((t) => t.isRead.equals(0)))
        .write(const MessagesCompanion(isRead: Value(1)));
  }

  /// Raise a message's status to what its peer reported.
  ///
  /// [messageId] is the row, not a wire id — the caller runs the wire id
  /// back to a row first. [status] is `delivered` or `read`. Receipts
  /// arrive out of order and can be repeated, so a late one must never
  /// walk a message backwards: `read` only lands on something still
  /// waiting to be read, `delivered` only on something that had not
  /// arrived yet, and neither overrides a send that failed outright.
  Future<void> ackMessage(int messageId, String status) {
    final allowed = status == 'read'
        ? const ['queued', 'sent', 'delivered']
        : const ['queued', 'sent'];
    return (update(messages)
          ..where((t) => t.id.equals(messageId) & t.status.isIn(allowed)))
        .write(MessagesCompanion(status: Value(status)));
  }

  /// The wire ids a read receipt is still owed for in [conversationId].
  ///
  /// These are the ids carried on rows that *arrived from* the peer.
  /// Acknowledging our own outbound rows would be telling the other end
  /// something about messages it was the one that sent.
  ///
  /// `is_read = 0` is what keeps it honest: [markConversationRead] clears
  /// it, so opening a chat a second time finds nothing left to say.
  Future<List<String>> readPendingIds(int conversationId) {
    final query = select(messages)
      ..where((t) =>
          t.conversationId.equals(conversationId) &
          t.isRead.equals(0) &
          t.status.equals('received') &
          t.externalMessageId.isNotNull());
    return query.map((row) => row.externalMessageId!).get();
  }

  Future<int> deleteMessage(int id) {
    return (delete(messages)..where((t) => t.id.equals(id))).go();
  }

  /// Messages that could not be handed to their peer yet, oldest first.
  ///
  /// Oldest-first so the outbox drains in the order the user wrote it.
  /// Unreachable peers fail fast, so a stuck conversation cannot hold
  /// up a message that now has somewhere to go.
  Future<List<Message>> queuedMessages({int limit = 50}) {
    return (select(messages)
          ..where((t) => t.status.equals('queued'))
          ..orderBy([(t) => OrderingTerm.asc(t.createdAt)])
          ..limit(limit))
        .get();
  }

  /// Every row the outbox still owes, oldest first, unpaginated.
  ///
  /// I9.8.a — the cap needs the whole queue to know what is over it,
  /// and eviction walks oldest-first, so the order is total: [id]
  /// breaks the [createdAt] ties that fast in-memory writes share,
  /// which keeps "oldest" from meaning "arbitrary".
  Future<List<Message>> allQueuedMessages() {
    return (select(messages)
          ..where((t) => t.status.equals('queued'))
          ..orderBy([
            (t) => OrderingTerm.asc(t.createdAt),
            (t) => OrderingTerm.asc(t.id),
          ]))
        .get();
  }

  // ── BLE Transport helpers ──

  /// Find a conversation linked to a specific peer device.
  Future<Conversation?> getConversationByPeerDevice(String peerDeviceId) {
    return (select(conversations)
          ..where((t) => t.peerDeviceId.equals(peerDeviceId))
          ..limit(1))
        .getSingleOrNull();
  }

  /// Create a conversation linked to a peer device.
  Future<int> createConversationWithPeer(String title, String peerDeviceId) {
    final now = DateTime.now();
    return into(conversations).insert(
      ConversationsCompanion.insert(
        title: title,
        peerDeviceId: Value(peerDeviceId),
        createdAt: now,
        updatedAt: now,
      ),
    );
  }

  /// Insert a message received from a peer, with deduplication.
  ///
  /// Returns the message ID, or null if a message with the same
  /// [externalMessageId] already exists (duplicate).
  ///
  /// [silent] is for protocol rows — attachment slices — that must
  /// persist for reassembly without ever reading as mail: no badge,
  /// no receipt owed, no preview.
  Future<int?> insertReceivedMessage({
    required int conversationId,
    required String content,
    required String externalMessageId,
    bool isEncrypted = false,
    bool silent = false,
  }) async {
    // Deduplication: the row it arrived in, or — I9.12.a — the
    // seen-set, if the row has since expired away and a replay is
    // knocking with the same id.
    final existing = await (select(messages)
          ..where((t) => t.externalMessageId.equals(externalMessageId))
          ..limit(1))
        .getSingleOrNull();
    if (existing != null) return null;
    if (await seenMessageId(externalMessageId)) return null;

    final id = await into(messages).insert(
      MessagesCompanion.insert(
        conversationId: conversationId,
        content: content,
        status: const Value('received'),
        externalMessageId: Value(externalMessageId),
        isRead: Value(silent ? 1 : 0),
        isEncrypted: Value(isEncrypted ? 1 : 0),
        createdAt: DateTime.now(),
      ),
    );
    await _rememberSeen(externalMessageId);
    await (update(conversations)..where((t) => t.id.equals(conversationId)))
        .write(ConversationsCompanion(
      updatedAt: Value(DateTime.now()),
    ));
    return id;
  }

  /// Check whether a message with the given external ID exists —
  /// either as a row or, past that row's lifetime, as a sighting
  /// in the seen-set (I9.12.a).
  Future<bool> messageExists(String externalMessageId) async {
    final existing = await (select(messages)
          ..where((t) => t.externalMessageId.equals(externalMessageId))
          ..limit(1))
        .getSingleOrNull();
    if (existing != null) return true;
    return seenMessageId(externalMessageId);
  }

  /// Whether [externalMessageId] has been accepted before, however long
  /// ago — and whether the message row it came in has long since gone.
  Future<bool> seenMessageId(String externalMessageId) async {
    final row = await (select(seenMessageIds)
          ..where((t) => t.externalMessageId.equals(externalMessageId))
          ..limit(1))
        .getSingleOrNull();
    return row != null;
  }

  /// How many wire ids the seen-set currently remembers.
  Future<int> seenIdCount() {
    return seenMessageIds.count().getSingle();
  }

  /// Record [externalMessageId] as accepted, keeping the set within
  /// [seenIdsCap].
  ///
  /// An id already in the set is re-sighted rather than duplicated:
  /// the replace writes a fresh row, which both keeps the table
  /// clean and puts a recently re-seen id at the end of the shed
  /// order — the least likely to be replayed next.
  Future<void> _rememberSeen(String externalMessageId) async {
    await into(seenMessageIds).insert(
      SeenMessageIdsCompanion.insert(
        externalMessageId: externalMessageId,
        seenAt: DateTime.now(),
      ),
      mode: InsertMode.insertOrReplace,
    );

    final count = await seenIdCount();
    if (count > seenIdsCap) {
      // Shed the oldest sightings first — they are the least likely
      // to still be travelling anywhere.
      final shed = await (select(seenMessageIds)
            ..orderBy([(t) => OrderingTerm.asc(t.seq)])
            ..limit(count - seenIdsCap))
          .get();
      for (final row in shed) {
        await (delete(seenMessageIds)
              ..where((t) => t.seq.equals(row.seq)))
            .go();
      }
    }
  }

  /// Every slice of one attachment held in [conversationId].
  ///
  /// Read back on each arrival so a restarted app resumes where the
  /// radio left off instead of nursing half a file in memory.
  Future<List<Message>> segmentsFor(int conversationId, String segId) {
    return (select(messages)
          ..where((t) =>
              t.conversationId.equals(conversationId) &
              t.content.like('[seg:$segId:%')))
        .get();
  }

  // ── Local Identity operations ──

  /// Get the local identity (returns null if not created yet).
  Future<LocalIdentityData?> getLocalIdentity() {
    return (select(localIdentity)..limit(1)).getSingleOrNull();
  }

  /// Create a new local identity.
  ///
  /// Enforces single-row invariant: if a local identity already exists,
  /// returns the existing one instead of creating a duplicate.
  Future<LocalIdentityData> createLocalIdentity({
    required String displayName,
    String? publicKey,
  }) async {
    // Enforce single-row invariant
    final existing = await getLocalIdentity();
    if (existing != null) {
      return existing;
    }

    final now = DateTime.now();
    final id = await into(localIdentity).insert(
      LocalIdentityCompanion.insert(
        id: const Value(1),
        displayName: displayName,
        createdAt: now,
        publicKey: Value(publicKey),
      ),
    );
    return (select(localIdentity)..where((t) => t.id.equals(id)))
        .getSingle();
  }

  /// Update the local identity's public key and identity ID.
  Future<void> updateLocalIdentityCrypto({
    required int id,
    required String identityId,
    required String publicKey,
  }) async {
    await (update(localIdentity)..where((t) => t.id.equals(id))).write(
      LocalIdentityCompanion(
        identityId: Value(identityId),
        publicKey: Value(publicKey),
      ),
    );
  }

  /// Update the local identity's profile (display name and about).
  Future<void> updateLocalIdentityProfile({
    required int id,
    required String displayName,
    String? about,
  }) async {
    await (update(localIdentity)..where((t) => t.id.equals(id))).write(
      LocalIdentityCompanion(
        displayName: Value(displayName),
        about: Value(about),
      ),
    );
  }

  // ── Peer Identity operations ──

  /// Get a peer identity by ID.
  Future<PeerIdentity?> getPeerIdentity(int id) {
    return (select(peerIdentities)
          ..where((t) => t.id.equals(id))
          ..limit(1))
        .getSingleOrNull();
  }

  /// Get a peer identity by identityId (nullable).
  Future<PeerIdentity?> getPeerIdentityByIdentityId(String identityId) {
    return (select(peerIdentities)
          ..where((t) => t.identityId.equals(identityId))
          ..limit(1))
        .getSingleOrNull();
  }

  /// Get all known peer identities.
  Future<List<PeerIdentity>> getAllPeerIdentities() {
    return select(peerIdentities).get();
  }

  /// Watch all known peer identities.
  Stream<List<PeerIdentity>> watchPeerIdentities() {
    return select(peerIdentities).watch();
  }

  /// Insert or update a peer identity.
  Future<void> upsertPeerIdentity({
    required String displayName,
    required DateTime createdAt,
    String? identityId,
    String? publicKey,
    DateTime? lastSeenAt,
    String? keyAgreementPublicKey,
  }) async {
    // If identityId is provided, check for existing peer
    if (identityId != null) {
      final existing = await getPeerIdentityByIdentityId(identityId);
      if (existing != null) {
        await (update(peerIdentities)
              ..where((t) => t.id.equals(existing.id)))
            .write(PeerIdentitiesCompanion(
          displayName: Value(displayName),
          lastSeenAt: Value(lastSeenAt),
          keyAgreementPublicKey: Value(keyAgreementPublicKey),
        ));
        return;
      }
    }

    // Insert new peer
    await into(peerIdentities).insert(
      PeerIdentitiesCompanion.insert(
        identityId: Value(identityId),
        publicKey: Value(publicKey),
        displayName: displayName,
        createdAt: createdAt,
        lastSeenAt: Value(lastSeenAt),
        keyAgreementPublicKey: Value(keyAgreementPublicKey),
      ),
    );
  }

  /// Mark a message row as having traveled encrypted.
  ///
  /// Called on the exact path that encrypted the bytes — never
  /// speculatively — so the lock in the thread describes history,
  /// not intent.
  Future<void> setMessageEncrypted(int messageId) {
    return (update(messages)..where((t) => t.id.equals(messageId))).write(
      const MessagesCompanion(isEncrypted: Value(1)),
    );
  }

  /// Delete a peer identity.
  Future<int> deletePeerIdentity(int id) {
    return (delete(peerIdentities)..where((t) => t.id.equals(id))).go();
  }

  /// Update a peer's display name.
  Future<void> updatePeerDisplayName({
    required int id,
    required String displayName,
  }) async {
    await (update(peerIdentities)..where((t) => t.id.equals(id))).write(
      PeerIdentitiesCompanion(displayName: Value(displayName)),
    );
  }

  /// Update a peer's key-agreement public key.
  Future<void> updatePeerKeyAgreementPublicKey({
    required int id,
    required String keyAgreementPublicKey,
  }) async {
    await (update(peerIdentities)..where((t) => t.id.equals(id))).write(
      PeerIdentitiesCompanion(
        keyAgreementPublicKey: Value(keyAgreementPublicKey),
      ),
    );
  }

  /// The X25519 key-agreement public key we hold for [identityId], if any.
  Future<String?> peerKeyAgreementKey(String identityId) async {
    final peer = await getPeerIdentityByIdentityId(identityId);
    return peer?.keyAgreementPublicKey;
  }

  /// Record a peer's X25519 key-agreement public key.
  ///
  /// Creates the peer row (as 'Unknown') when first contact arrives
  /// before QR: someone who messages us is a peer, verified or not.
  /// A key that changes for a known identity is overwritten with a
  /// warning — keys derive deterministically from the identity seed, so
  /// an honest peer's key never changes, and clinging to a stale one
  /// would only break encryption without stopping an attack.
  Future<void> storePeerKeyAgreementPublicKey({
    required String identityId,
    required String keyAgreementPublicKey,
  }) async {
    final existing = await getPeerIdentityByIdentityId(identityId);
    if (existing == null) {
      await into(peerIdentities).insert(
        PeerIdentitiesCompanion.insert(
          identityId: Value(identityId),
          publicKey: Value(identityId),
          displayName: 'Unknown',
          createdAt: DateTime.now(),
          keyAgreementPublicKey: Value(keyAgreementPublicKey),
        ),
      );
      return;
    }
    if (existing.keyAgreementPublicKey?.toLowerCase() ==
        keyAgreementPublicKey.toLowerCase()) {
      return;
    }
    if (existing.keyAgreementPublicKey != null) {
      AppLogger.warning(
        'AppDatabase: key-agreement key changed for $identityId — '
        'replacing',
      );
    }
    await updatePeerKeyAgreementPublicKey(
      id: existing.id,
      keyAgreementPublicKey: keyAgreementPublicKey,
    );
  }

  /// Update a peer's last seen BLE address.
  ///
  /// Used for identity change detection (I6.10).
  Future<void> updatePeerLastSeenBleAddress({
    required int id,
    required String? lastSeenBleAddress,
  }) async {
    await (update(peerIdentities)..where((t) => t.id.equals(id))).write(
      PeerIdentitiesCompanion(
        lastSeenBleAddress: Value(lastSeenBleAddress),
      ),
    );
  }

  // ── Trust persistence operations (I6.8) ──

  /// Load all persisted trust records from the database.
  Future<List<PeerTrustRecord>> loadAllTrust() async {
    final rows = await customSelect(
      'SELECT identity_id, trust_state, verified_at, verification_method, trusted_at '
      'FROM peer_identities '
      "WHERE trust_state != 'unknown' AND identity_id IS NOT NULL",
    ).get();
    return rows.map((row) {
      return PeerTrustRecord(
        peerIdentityId: row.read<String>('identity_id'),
        trustState: row.read<String>('trust_state'),
        verifiedAt: row.read<DateTime?>('verified_at'),
        verificationMethod: row.read<String?>('verification_method'),
        trustedAt: row.read<DateTime?>('trusted_at'),
      );
    }).toList();
  }

  /// Persist trust state for a peer.
  ///
  /// Uses the peer's [identityId] (cryptographic identity) as the key.
  /// If no peer record exists with that identityId, this is a no-op.
  Future<void> savePeerTrust({
    required String peerIdentityId,
    required String trustState,
    DateTime? verifiedAt,
    String? verificationMethod,
    DateTime? trustedAt,
  }) async {
    await (update(peerIdentities)
          ..where((t) => t.identityId.equals(peerIdentityId)))
        .write(PeerIdentitiesCompanion(
      trustState: Value(trustState),
      verifiedAt: Value(verifiedAt),
      verificationMethod: Value(verificationMethod),
      trustedAt: Value(trustedAt),
    ));
  }
}

LazyDatabase _openConnection() {
  return LazyDatabase(() async {
    final dbFolder = await getApplicationDocumentsDirectory();
    final file = File(p.join(dbFolder.path, 'onebit.sqlite'));
    AppLogger.info('Database path: ${file.path}');
    return NativeDatabase.createInBackground(file);
  });
}

/// Lightweight data class for persisted trust records.
class PeerTrustRecord {
  const PeerTrustRecord({
    required this.peerIdentityId,
    required this.trustState,
    this.verifiedAt,
    this.verificationMethod,
    this.trustedAt,
  });

  final String peerIdentityId;
  final String trustState;
  final DateTime? verifiedAt;
  final String? verificationMethod;
  final DateTime? trustedAt;
}
