# Lattice security model

> What Lattice protects, what remains visible, and which assumptions still matter.

Lattice is designed to preserve message confidentiality and authenticity while
using nearby, potentially untrusted devices as relays. It does **not** claim to be
“100% secure” or “unhackable.” Security depends on correct identity verification,
device integrity, platform behavior, and the user's operational environment.

## Contents

- [Protection summary](#protection-summary)
- [Cryptographic building blocks](#cryptographic-building-blocks)
- [Identity and verification](#identity-and-verification)
- [Group messaging](#group-messaging)
- [Sealed-sender boundary](#sealed-sender-boundary)
- [Metadata and traffic analysis](#metadata-and-traffic-analysis)
- [Threat model](#threat-model)
- [Storage and platform security](#storage-and-platform-security)
- [In-app updater](#in-app-updater)
- [Delivery and acknowledgement semantics](#delivery-and-acknowledgement-semantics)
- [Background reliability](#background-reliability)
- [Denial-of-service considerations](#denial-of-service-considerations)
- [Operational recommendations](#operational-recommendations)

## Protection summary

| Security property | Current approach |
| --- | --- |
| Message confidentiality | Inner messages are encrypted for the intended recipient with ChaCha20-Poly1305 |
| Message integrity | AEAD authentication protects the sealed payload and associated packet context |
| Sender authenticity | Ed25519 signatures are verified inside the recipient-only envelope |
| Peer discovery authenticity | Presence beacons are signed by the discovered identity |
| Identity verification | QR safety numbers let users detect identity substitution during verification |
| Profile freshness (v2.4.1) | Signed monotonic profile revisions over canonical `mesh/profile/v1` bytes; rollback, unsigned downgrade after a signed revision, and content substitution are rejected (no key transparency) |
| Discovery identity privacy (v2.4.1) | BLE service data carries a rotating 12-byte token per five-minute epoch instead of the stable destination hint; scan results do not create placeholder peers |
| Relay isolation | Relays route outer headers and ciphertext without decrypting inner messages |
| Recipient binding | Recipient information is checked inside the ciphertext |
| Rich content protection | Photo thumbnails, coordinates, GIF IDs, emoji, and reactions travel inside the same sealed envelopes |
| Local data minimization | Profile, full photos, and reactions stay in app-private storage; media is re-encoded to strip EXIF |
| Location consent | Coordinates are shared only after a per-action permission request and live sharing expires after 15 minutes |
| Local retention control | Bundle age/hop expiry, storage caps, and eviction limit stale relay data |
| Local data at rest | SQLCipher-encrypted database; its 256-bit key and identity private seeds are wrapped by an Android Keystore AES-GCM key |
| Durable delivery bookkeeping (v2.4.1) | Delivery, message insert, status/seen-ID, custody, transmission log, receipt confirmation, and local-send mutations commit in one SQLite transaction and roll back together on failure |
| Replay resistance (limited) | Destinations commit packet IDs to `seen_packets` only after authentication for the retention horizon; relays keep a bounded temporary in-memory seen cache. There is no full replay or anti-abuse protocol |
| Identity recovery | Explicit offline recovery code restores the Ed25519/X25519 seeds after a local identity wipe; new v2.4.1 backups are passphrase-encrypted (`lattice-key:v2:`, PBKDF2-HMAC-SHA256 + AES-256-GCM), while legacy `lattice-key:v1:` codes remain importable |
| In-app updates | HTTPS manifest and APK, bounded download, mandatory SHA-256/size, and package/version/signing-certificate verification before installer handoff |

These mechanisms protect specific parts of the system. They do not make a
compromised endpoint trustworthy, hide all network metadata, or guarantee delivery.
The published v2.4.0 release implements the P0 storage, identity-key, log,
packet-ID, bounded-seen-cache, and channel-bound queue fixes described here. The
v2.4.1 source adds transactional delivery/receipt storage, rotating BLE
advertisement tokens, passphrase-encrypted recovery codes with legacy import, a
complete identity-change wipe, signed profile revisions with rollback
protection, reassembly quotas/origin binding, FFI hardening, and an external
release-signing gate; the source declares `2.4.1` / `versionCode 9`, and no
v2.4.1 release has been published. Forward
secrecy/session ratchets, MLS-style group membership and key rotation, relay
quotas/rate limits, capability negotiation, fuzzing, and independent
cryptographic review remain open (see [Feature status](FEATURE_STATUS.md)).

## Cryptographic building blocks

| Primitive | Role in Lattice |
| --- | --- |
| **Ed25519** | Persistent device identity, presence signatures, inner-message signatures, and signed profile revisions |
| **X25519** | Ephemeral-to-recipient key agreement for sealed messages |
| **BLAKE3** | Key derivation, destination hints, safety-number derivation, deterministic identifiers, and rotating BLE advertising tokens |
| **ChaCha20-Poly1305** | Authenticated encryption of the inner envelope |
| **PBKDF2-HMAC-SHA256 / AES-256-GCM** | Recovery-code v2 passphrase KDF and authenticated encryption (JCA, with PBKDF2 derived directly over `Mac` for API 24 compatibility) |
| **SQLCipher (bundled)** | Full-database AES-256 encryption at rest (all tables, WAL, journal); raw 256-bit key wrapped by Android Keystore |
| **Android Keystore** | Hardware-backed (StrongBox where available) AES-GCM wrapping of the SQLCipher key and identity private seeds; blobs stored in app-private SharedPreferences |

Each sealed envelope generates a fresh ephemeral X25519 key pair from `OsRng`, a
fresh random 96-bit ChaCha20-Poly1305 nonce, and a per-packet UUIDv7 packet ID.
The associated data binds the ciphertext to `packet_id`, `dest_hint`, and
`packet_type`; the inner signed header binds the sender keys, recipient key,
creation time, content type, and body length. Destinations commit a packet ID to
the encrypted `seen_packets` table only after the sealed envelope authenticates;
malformed, unauthenticated, or expired frames do not consume a legitimate ID.
Relays cannot authenticate inner envelopes, so they keep a bounded in-memory
seen cache (expiry-checked first, never persisted) and forward authenticated
custody traffic; duplicate suppression there is temporary and not a durable
replay policy. Replay protection is therefore a finite-window duplicate filter,
not a strong anti-replay or anti-flooding service. There is no symmetric session
ratchet: the recipient's static X25519 key and sender's long-term Ed25519 key
make compromise of an identity seed retroactively damaging for captured
payloads.

The exact formats and validation rules are part of the protocol implementation in
`crates/crypto` and `crates/protocol`. See [System architecture](ARCHITECTURE.md)
for the envelope layout and associated-data binding.

## Identity and verification

### Trust on first use

A newly discovered peer begins in a **TOFU** (trust on first use) state. TOFU makes
subsequent identity changes visible to the application, but the first contact is
not, by itself, proof that the peer is the person or device the user expects.

### QR and safety-number verification

Users can verify a contact by scanning its QR code and comparing the derived safety
number. The number is derived symmetrically from the two Ed25519 identity keys, so
both sides should obtain the same value for the same pair of identities.

A successful verification upgrades the peer to **Verified** in the UI. Verification
is meaningful only when the QR code or safety number is checked through an authentic
channel—for example, in person or through another channel the user already trusts.

### Practical limitations

- A verified identity confirms the key pair verified by the user, not the intentions
  of the person operating it.
- If a device is restored or reinstalled without its previous key material, its
  identity changes and must be verified again.
- Users should treat an unexpected identity change as a reason to pause and verify,
  not as a routine prompt to accept.

### Identity recovery and key lifecycle

- Identity keys are generated on first run. On Android, `KeystoreHelper`
  generates the seeds before the database is opened and passes them to
  `onebit_mesh_node_open_with_seeds`; other callers/tests can use Rust's
  `Identity::generate`. The raw 32-byte Ed25519 and X25519 seeds are **never
  stored in the database**. They are wrapped by an Android Keystore AES-GCM key
  (StrongBox where available) and the encrypted blobs are stored in app-private
  SharedPreferences. The `local_identity` table holds only the public keys and
  a `keystore_alias` metadata column.
- The SQLCipher database is encrypted at rest with a random 256-bit key that is
  likewise wrapped by the same Android Keystore key. The database file, WAL,
  and journal siblings contain no plaintext.
- **Backup keys** in v2.4.1 prompts for a non-empty
  passphrase and copies a v2 code
  `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:<iterations>:<salt_hex>:<nonce_hex>:<ciphertext_hex>`
  to the clipboard. The KDF is PBKDF2-HMAC-SHA256 implemented directly over
  `Mac` for API 24 compatibility; by default it uses 120,000 iterations and
  accepts 10,000–300,000. Each code uses a random 16-byte salt, a random 12-byte
  nonce, AES-256-GCM with a 128-bit tag and AAD `lattice-key:v2`, and encrypts
  the 64-byte Ed25519/X25519 seed pair. Legacy
  `lattice-key:v1:<64-hex-ed25519-seed>:<64-hex-x25519-seed>` codes remain
  importable. On Android 13+ the clipboard entry is marked sensitive where
  supported, but keyboards, clipboard managers, and other apps with clipboard
  access can still observe it; treat the code and passphrase like private keys,
  store them separately, and clear the clipboard afterward.
- **Restore keys** accepts a v2 code with its passphrase or a legacy v1 code.
  Malformed input, wrong passphrases, altered headers/fields, and tampered
  ciphertext are rejected without changing the current identity. On success it
  tears down the node and BLE/GATT state, then `IdentityChangeWipe.wipe` removes
  `mesh_relay.db` and its `-wal`/`-shm`/`-journal` siblings, clears known and
  discovered `lattice_`/`mesh_` SharedPreferences and deletes `.xml.bak`/
  `.xml.tmp` sidecars, recursively clears `filesDir`, `cacheDir`,
  `externalCacheDir`, and `noBackupFilesDir`, clears the wrapped Keystore blobs,
  and deletes the Keystore wrapping-key alias. Only
  `lattice_profile/onboarded_v2` is preserved; all profile fields, peers,
  verification state, database-backed message history, groups, chat metadata,
  avatars/media, caches, and queued bundles belonging to the replaced identity
  are intentionally lost. The restored seeds are wrapped under a fresh Keystore
  key and the node is reopened through `onebit_mesh_node_open_with_seeds`.
  Contacts must re-verify the restored key. If the wipe reports a failure, the
  service refuses to rebuild.
- **Reset identity** uses the same teardown/wipe path, clears all Keystore blobs
  and deletes the wrapping-key alias, then generates fresh identity seeds and a
  new database key before the new database is opened. It also preserves only
  `lattice_profile/onboarded_v2` and refuses to rebuild if the wipe reports
  failure.
- **Fail closed:** if the database already records a local identity but the
  wrapped identity seeds are missing from Keystore-backed storage, native open
  fails and the service does not start. Lattice does not silently replace the
  user's identity in that situation; recovery requires **Restore keys** with a
  saved recovery code or an explicit **Reset identity**.
- A v2 recovery code is encrypted under the user's passphrase, so an attacker who
  obtains only the code must guess the passphrase offline; weak or reused
  passphrases provide little protection. A legacy v1 code remains raw,
  unauthenticated key material. Anyone who possesses either code (and the v2
  passphrase) can impersonate that identity, decrypt future traffic addressed to
  it, and decrypt captured payloads encrypted to that static identity key. There
  is no hardware-backed recovery of the code itself, scheduled rotation,
  revocation broadcast, or key-transparency mechanism; removing or re-verifying
  a contact is local state only. Previously captured traffic remains decryptable
  if the old static identity key leaks.
- **Crash recovery:** restore/reset tears down the node and wipes identity state
  before rebuilding. A crash or rebuild failure between those steps can leave
  the node unstarted; on a later normal launch a missing identity row (fresh
  database) starts a new identity, while a database that still has an identity
  row but no protected seeds fails closed. Restoring an old identity then
  requires its recovery code; queued data is not atomically preserved or
  restored. The identity wipe spans SQLite, SharedPreferences, files, and
  Keystore rather than one transaction, and a wipe failure aborts reconstruction.
  SQLite WAL and the transactional store operations described below handle
  normal process crashes and individual delivery/receipt updates, not this
  explicit teardown window. On first run or restore, identity seeds are wrapped
  in Keystore before the database is opened, avoiding a window where a fresh
  database exists without recoverable seeds.

## Group messaging

User-created groups are local fan-out lists over point-to-point sealed envelopes,
not a group-key protocol:

- `groupcreate` and `groupchat` envelopes carry the group ID, name, and full
  member list inside the sealed payload. The sender seals one copy per selected
  member over direct links or store-and-forward bundles and stores its own local
  copy, so member devices can recreate the group and file the unwrapped inner
  body in the group thread. Relays see only outer metadata, but every member sees
  the full member list and the sender name carried in the inner body.
- There is no MLS, sender-key ratchet, group forward secrecy, or cryptographic
  membership/commit ordering. A member added or removed locally by editing app
  state is not cryptographically enforced against other members; there is no
  post-creation membership management UI or revocation protocol. Group messages
  are protected independently for each recipient under the same static identity
  and recipient-binding model as direct messages.
- Sending a group message costs O(members) sealed envelopes, airtime, and relay
  storage. Delivery bars reflect acknowledgements from members this device has
  observed; they do not prove every member received or read the message.
- Creation and message fan-out target members known to the sender's current node
  list; offline members receive copies when the DTN bundle later reaches them.
  Group reactions and some per-device message operations remain local because
  device-local message IDs differ.

## Sealed-sender boundary

Lattice separates routing from message secrecy:

```text
Relay-visible outer header          Recipient-only inner envelope
──────────────────────────          ─────────────────────────────
packet ID, type, flags              sender identity and public keys
TTL and hop count                   recipient identity
destination hint                    creation time and content type
creation time                       message body
ciphertext length                   Ed25519 signature
```

The inner envelope is signed and encrypted. The recipient validates the sender,
recipient, packet context, and message integrity during decryption. A relay cannot
read the inner sender or body merely by forwarding the bundle.

This is **sender confidentiality from the message envelope**, not a promise of
network anonymity.

## Metadata and traffic analysis

Even with sealed messages, observers may learn information from radio activity and
the outer protocol. Depending on their vantage point, this can include:

- that two devices were nearby or communicated at a particular time;
- packet sizes, fragment counts, contact durations, and exchange timing;
- outer packet IDs, packet types, destination hints, creation times, TTL, and hops;
- signed presence information advertised for discovery;
- rotating BLE advertising tokens and link timing;
- approximate proximity inferred from Bluetooth signal behavior; and
- delivery patterns inferred by repeatedly observing contacts.

In the v2.4.1 source, BLE scan-response service data carries a
12-byte token `BLAKE3("mesh/adv-ephemeral-v2" || dest_hint || process_nonce ||
epoch)` with a five-minute epoch rather than the legacy stable
`dest_hint[8] + nonce[4]` payload. Android deduplicates duplicate links by token
within an epoch, reconciles them using authenticated Ed25519 presence identity,
and scanning never creates placeholder peer rows. Other radio identifiers,
presence timing, outer packet destination hints, and signed beacons can still
permit correlation.

Destination hints are not encryption keys and should not be treated as anonymous
identifiers with no correlation risk. Users requiring protection against a global
or highly capable traffic-analysis adversary need additional architectural and
operational measures beyond the current implementation.

## Threat model

| Scenario | Expected protection | Important boundary |
| --- | --- | --- |
| Passive relay reads forwarded bundles | Inner sender and body remain encrypted | Outer metadata and ciphertext are visible |
| Relay modifies ciphertext | AEAD verification causes rejection | Modified traffic can still be dropped |
| Relay rebinds a message to another recipient | Inner recipient and packet-context checks prevent simple rebinding | Replay and flooding still consume resources |
| Attacker impersonates an unverified contact | Signatures bind data to a key, but the user may trust the wrong key | Use QR/safety-number verification |
| Attacker impersonates a verified contact | Requires the corresponding private identity key or a compromised verification process | Device and verification-channel integrity are essential |
| Attacker physically controls a device | No guarantee for plaintext already accessible on that endpoint | Use OS lock, updates, encryption, and device revocation procedures |
| Recipient retains or shares plaintext | The protocol cannot control an authorized recipient after decryption | Choose recipients carefully |
| Group member or recipient observes group metadata | Members see the full group member list and sender name inside sealed group envelopes | Treat group membership as visible to every member; no MLS/revocation exists |
| Attacker obtains a recovery code or clipboard contents | For v2, offline passphrase guessing is required; once the passphrase is known (or for legacy v1), full identity impersonation and decryption of traffic sealed to that identity follows | Treat the code and passphrase like private keys; weak passphrases, clipboard managers, and keyboards are in the exposure surface |
| Attacker replays, rolls back, or tampers with a signed profile update | Working tree verifies Ed25519 over canonical revision/content and stores accepted revision/signature/digest; rollback, unsigned downgrade, and content substitution are rejected | Legacy unsigned profiles are accepted until the first signed revision; revision state is local SharedPreferences with no key transparency or cross-device ordering |
| Nearby observer tracks BLE discovery traffic | Working tree rotates the advertising service-data token every five minutes; scans create no placeholder peers | Other radio identifiers, link timing, and signed presence beacons can still correlate devices |
| Attacker compromises the update manifest host TLS | Can alter manifest fields, but cannot install an APK signed by a different key | Package/signing-certificate verification against the installed app is the second barrier |
| Adversary jams Bluetooth or refuses relay service | Not preventable by message cryptography | Delivery is opportunistic, not guaranteed |
| Global observer analyzes contacts and timing | Current design does not provide strong traffic-analysis resistance | Treat metadata exposure as part of the risk model |

## Storage and platform security

Lattice stores relay/protocol state, messages, peers, and local identity public
keys in a bundled **SQLCipher** database at the app's private
`databases/mesh_relay.db` (vendored `libsqlite3-sys` built with SQLCipher and
LibTomCrypt; WAL mode, `synchronous=NORMAL`, `temp_store=MEMORY`,
`foreign_keys=ON`, and a busy timeout on every open). The entire database,
including WAL and journal files, is encrypted at rest; relay storage is bounded,
expired bundles are pruned, and `seen_packets` is pruned on the same retention
horizon.

- **Database key:** a random 256-bit key is generated on first run and supplied
  to SQLCipher as a raw key, bypassing passphrase KDF. It is never written to
  the database or logs; it is wrapped with an Android Keystore AES-GCM key and
  stored as an app-private SharedPreferences blob.
- **Identity seeds:** the Ed25519 and X25519 private seeds are stored only as
  separate Keystore-wrapped blobs, not in the database. The `local_identity`
  row stores public keys and `keystore_alias = 'android-keystore'` metadata
  only. Legacy `ed25519_seed`/`x25519_seed` columns in a migrated plaintext
  database are cleared after the seeds are wrapped.
- **Keystore key:** generated with `AndroidKeyStore`, AES-256-GCM, no user
  authentication requirement, StrongBox-backed when API 28+ and available, with
  fallback to a TEE/software-backed Keystore key otherwise. The key is
  non-exportable. Wrapped blobs use per-encryption random IVs and `commit()` so
  key material is durable before the database is opened.
- **Migration:** a legacy plaintext database is exported with
  `sqlcipher_export()` into a fresh encrypted file, verified with
  `PRAGMA integrity_check`, swapped into place, and its plaintext file and
  WAL/SHM/journal siblings are deleted.
- **Verification guard:** `verify_sqlcipher` checks `PRAGMA cipher_version` and
  refuses to open if the linked native library is not SQLCipher; opening with a
  wrong key or an unkeyed plaintext file fails with `StoreError::InvalidKey`.

Limits and residual risks:

- SQLCipher, the vendored build, the v2.4.1 recovery v2 KDF/AEAD,
  rotating BLE token, signed-profile checks, FFI hardening, and transactional
  store changes have **not had an independent cryptographic/security review**.
  The published v2.4.0 APK is debug-signed and debuggable (`run-as` works on
  debug builds); treat it as a development build rather than a hardened
  production distribution. Release tasks in the v2.4.1 source require
  external private keystore material and fail without it; no release build,
  certificate rotation, or publishing has been performed.
- Root access, a compromised OS, or code execution inside the app process can
  invoke Keystore operations as the app and read decrypted data or unwrap keys
  while the device is unlocked. Keystore raises the bar against raw file
  extraction and offline database copying; it is not a defense against a fully
  compromised running device. A locked device with file-based encryption adds
  platform protection.
- Android auto-backup is disabled (`allowBackup=false`, with backup and
  extraction rules excluding app data), but a user-selected Settings backup JSON
  and recovery codes copied to the clipboard remain explicit exports. New v2
  recovery codes are passphrase-encrypted, while legacy v1 codes are raw seeds;
  neither form is covered by Android auto-backup.
- SQLite WAL protects against ordinary process crashes, and in the v2.4.1 source
  `StoreOp`/`apply_atomic` commits delivery, message insert, status
  and seen-ID, custody, transmission-log, receipt-confirmation, and local-send
  mutations in a single SQLite transaction that rolls back on failure. Profile,
  group, chat-metadata, media, and SharedPreferences updates spanning stores,
  and the identity-change wipe/rebuild, are still not written in one
  transaction. Identity restore/reset wipes database, preferences, files, and
  Keystore state before reopening; a crash in that window can leave the old
  state unrecoverable unless the recovery code was saved, and a wipe failure
  refuses reconstruction.
- There is no attestation, user-authentication-gated Keystore key, or backup of
  the Keystore wrapping key; factory reset or uninstall destroys it, and a
  failed unwrap fails closed rather than exposing data. If the Keystore key is
  invalidated or a wrapped blob fails AES-GCM authentication, the service cannot
  decrypt the existing database; it generates and stores a fresh database key
  and the native open fails, leaving the old encrypted database inaccessible.
  Old data requires the recovery-code/settings backup path, not key recovery.

### Local profile, media, and location

The name, about line, and avatar entered during onboarding are local data stored
in app-private SharedPreferences and files. When the profile is saved, the
display name is included in signed link-local presence beacons and the
name/about pair plus a compact base64 JPEG avatar is sent as a sealed profile
envelope to known peers, so their contact info and chat headers show the update.
A receiver writes the compact JPEG under `filesDir/peer_avatars/<ed25519-hex>.jpg`;
the sender's original avatar file stays local. Relays see only outer routing
metadata; peers attribute the update to the sealed sender's Ed25519 identity.
Contact info derives a peer's Lattice ID from that key and shows a local default
about line until a profile arrives. In the v2.4.1 source, local profile
saves allocate a strictly monotonic `profile_revision` and Rust signs canonical
`mesh/profile/v1` bytes (`revision_be64`, length-prefixed UTF-8 name and about,
and raw decoded photo bytes). Accepted peer state stores `(revision, signature,
contentDigest)` with `contentDigest` equal to SHA-256 of the canonical signed
bytes; incoming signed profiles are verified before acceptance, and bad
signatures, rollback, unsigned downgrade after a signed revision, and history or
content substitution are rejected. Legacy unsigned profiles remain accepted only
while no signed revision is stored for that peer. There is no key-transparency
log or cross-device ordering, and accepted revision state is local
SharedPreferences.

Chat photos chosen from the camera or gallery are decoded to a bitmap, resized to
at most 1280 px, and re-encoded as JPEG, which discards EXIF metadata including
GPS tags. The sender keeps the full file under `filesDir/lattice_media`; the
encrypted message carries only a compact thumbnail (about 300 px) and dimensions.
A receiver materialises that thumbnail as an app-private file and never receives
the sender's original file. GIF stickers and emoji are built-in catalogs, so no
third-party asset requests occur.

Location sharing is opt-in per message. Tapping Current location or Live location
requests fine/coarse location permission at that moment, reads a recent fix, and
places the coordinates inside the sealed envelope; no location is shared in the
background. Live location sends position updates while its conversation is open
for at most 15 minutes, then stops, and the bubble shows an ended state. Opening
coordinates in a maps app hands them to that external app via a `geo:` URI.

Because rich payloads are larger than a plain text message, their fragment
counts and timing remain visible to observers at the link layer, even though the
contents are encrypted. Device backups, screenshots, and shared storage of
exported files remain governed by the operating system and the user's choices.

### User-selected backup and uninstall

Android auto-backup (`allowBackup=false`) and device-to-device transfer are
disabled, so app data is excluded from cloud backup. The explicit Settings
**Back up data** action writes a user-chosen JSON file through the system
document picker. That file can contain the profile, avatar, chat photos, groups,
reactions, pin/delete metadata, and message history, so users should treat it as
sensitive and store it where the platform protects it. **Identity private keys
and recovery codes are not included.** **Restore backup** replaces local
profile/media/group/history data from that JSON without restoring identity keys.

Uninstalling Lattice removes its app-private database, preferences, and media.
A Settings backup must be restored manually after reinstall; the identity can
only be recovered if a saved `lattice-key:v2:` recovery code (with its
passphrase) or a legacy `lattice-key:v1:` code was kept separately. Debug-signed
APKs are debuggable, so a host with ADB access can use `run-as` to read app files
(the copied database and wrapped blobs are ciphertext) or instrument the app
process while it runs. Do not treat the app sandbox or Keystore wrapping as
protection against a host that controls a debuggable build or the running
process.

## In-app updater

`UpdateManager.kt` checks a JSON manifest and downloads an APK inside the app;
it never hands the URL to a browser. The production default manifest is
`https://github.com/PrathamWankhade/Lattice/releases/latest/download/update.json`,
overridable at build time with `-Plattice.updateManifestUrl=...` or
`LATTICE_UPDATE_MANIFEST_URL` (empty disables startup checks).

Validation enforced before the system installer is opened:

- **URL policy:** only `https` is accepted, except cleartext `http` for
  `localhost`, `127.0.0.1`, `::1`, and the Android emulator host alias
  `10.0.2.2`; URLs with credentials or other schemes are rejected. Redirects are
  followed manually (up to 5) and every hop is re-validated under the same policy.
  The Android network-security config also blocks cleartext globally except the
  listed debug aliases.
- **Bounds:** the manifest response is capped at 64 KiB (declared
  `Content-Length` and actual streamed bytes), the APK at 200 MiB, `notes` is
  rejected above 2,000 characters, and `versionName` at 128 characters. Downloads stream to an
  app-private `.part` file under `filesDir/updates`; exceeding the expected size,
  ending early, or any error deletes the partial/target file.
- **Manifest fields:** `versionCode` must be positive and greater than the
  installed code; `versionName`, `apkUrl`, a 64-hex `sha256`, and positive
  `sizeBytes` within the APK cap are required.
- **Package verification:** `Content-Length` (when present) and the exact written
  byte count must equal `sizeBytes`; the downloaded file's SHA-256 must match;
  `PackageManager` must parse the archive; its package name must equal `mesh.app`;
  its `versionCode` must equal the manifest and be newer than the installed app;
  and its signing certificate set must equal the installed app's current
  signer set. Any failure logs `Rejected update package: ...` under
  `LatticeUpdater`, deletes the package, and does **not** open the installer.
- **Handoff:** only a verified file is exposed through the app's own
  `FileProvider` with a temporary read grant to the system package installer.
  Missing “install unknown apps” permission routes to the system Settings page;
  the app resumes install only from its retained verified file state.

Trust boundaries: the manifest is not separately signed. Its integrity and
availability rely on GitHub/TLS, and the SHA-256 field only detects corruption or
tampering relative to that manifest. The final barrier is the signing-certificate
match against the installed app: a compromised manifest host cannot install an
APK with a different signing key, but it can withhold updates, point at a
compatible malicious package signed with the same key (if that key is stolen),
or trigger repeated bounded downloads. The published v2.4.0 APK is signed with
the standard Android debug keystore (signing-certificate SHA-256
`0f4705b28754bce34fca8fb0288221eead871cbff9348cb35279b10eadd2064b`); any
in-app update delivered to an existing v2.4.0 install must be signed with that
same certificate unless a certificate migration plan requires a manual install.
The v2.4.1 source's release Gradle tasks require external/private
keystore material (`lattice.release.*` Gradle properties or `LATTICE_RELEASE_*`
environment variables) with no debug fallback; no release keystore, certificate
rotation, migration plan, or release build has been performed. There
is no downgrade/rollback support, and the app does not independently detect a
successful system install until its own version changes on a later launch.
Automatic startup checks are persisted (default enabled); turning them off
skips the launch check and automatic downloads while manual Check still
contacts the channel. Silent failures leave the previous UI state; manual
checks surface errors. Release hygiene
should publish `update.json` and the APK with matching version, digest, size, and
signature.

## Delivery and acknowledgement semantics

A **Delivered** state means that the originating node processed a delivery
acknowledgement for the packet. Since v2.1.0 the recipient can return that
acknowledgement on the same link that delivered the message; this reduces UI
latency but does not change what the acknowledgement proves. It does not establish that:

- a person opened the conversation;
- a person read or understood the message;
- the message was not copied by the recipient; or
- every member of a mesh broadcast received it.

Similarly, **Waiting for connection** is a local transport state, not evidence that
a recipient is permanently unreachable. **Expired before delivery** means the
bundle is no longer eligible for forwarding under its current age or hop policy.

In the v2.4.1 source, delivery, message-insert, packet-status,
authenticated-seen-ID, custody, transmission-log, receipt-confirmation, and
local-send bookkeeping commits in single SQLite transactions and rolls back on
storage failure. That makes local accounting consistent, not a proof that a
person received or read anything; a peer's acknowledgement still reflects
transport receipt only.

## Background reliability

Lattice runs its mesh node in an Android foreground service
(`connectedDevice` type) with a wake lock, GATT server/client roles, scan and
advertise restart logic, and adaptive duty plans. That keeps discovery and
forwarding alive while Android permits the service to run, but it is not a
guarantee:

- Delivery is opportunistic. Queued DTN bundles wait until both a radio link and
  an active app process meet again; there is no push server or internet wake-up.
- Doze, vendor battery managers, revoked Bluetooth/Nearby/Location permissions,
  Bluetooth being toggled off, and process death can pause scanning,
  advertising, or link handling. Restart behavior differs by Android version and
  OEM.
- A notification channel and foreground notification improve process priority
  but can be disabled or hidden by the user. No background-delivery SLA,
  battery-use bound, or wake-on-demand mechanism is implemented.
- Emulator tests exercise app logic and the updater, but they do not validate
  real radio range, BLE background persistence, or vendor power management.
  Physical-device, long-duration testing is required before relying on delivery
  in a deployment.

## Denial-of-service considerations

Lattice includes several resource controls:

- per-link token buckets;
- bounded relay storage and eviction;
- bounded reassembly quotas (global and per-origin-peer pending-message limits,
  metadata caps, and link-peer origin binding in the v2.4.1 source);
- bounded FFI input sizes, panic boundaries, and poisoned-lock fail-closed
  behavior in the v2.4.1 source;
- anti-entropy exchange instead of unrestricted flooding;
- deterministic receipt identifiers;
- Bloom false-positive recovery probes;
- age and hop expiry; and
- updater manifest/APK caps, redirect limit, and per-attempt file cleanup.

These controls reduce accidental overload and straightforward abuse, but they do
not eliminate denial of service. A nearby adversary can still jam radio channels,
advertise malformed or excessive traffic, force repeated reconnects, send
oversized rich payloads up to the fragmentation limit, or discard bundles. A
malicious update host can also withhold updates or cause bounded repeat
downloads. Relay quotas/rate limits, group fan-out, and resource budgets should
be evaluated against real-device capacity before deployment; no continuous
fuzzing, sanitizer run, or independent adversarial review has been performed.

## Operational recommendations

1. **Verify important contacts in person.** Do not rely on TOFU alone for sensitive
   conversations.
2. **Protect the endpoint.** Use a strong device lock, current OS updates, and
   disk encryption. Lattice's database and identity seeds are encrypted or
   Keystore-wrapped, but the published debug-signed release APK is debuggable,
   the device UI still displays decrypted messages while the app runs, and a
   compromised OS or unlocked running device can invoke Keystore operations as
   the app. The v2.4.1 source adds an external-keystore requirement
   for release builds but has not produced a production-signed APK.
3. **Treat delivery as transport evidence.** Do not interpret it as a read receipt.
4. **Expect metadata exposure.** Avoid assuming that sealed sender hides proximity,
   contact timing, or traffic volume.
5. **Plan for loss and delay.** DTN delivery is opportunistic; critical operations
   need an independent confirmation channel where appropriate.
6. **Test the real deployment.** Device-specific BLE behavior, background limits,
   and physical security can differ substantially from simulator results.
7. **Review changes cryptographically.** Protocol, identity, envelope, and storage
   changes deserve focused review and regression tests before release.
8. **Guard recovery codes and passphrases.** Save the code offline like a private
   key, keep the v2 passphrase separate and strong, clear the clipboard after
   use, and remember that restoring wipes identity-scoped preferences, media,
   peers, trust state, database history, and queued bundles (preserving only the
   onboarding flag); contacts must re-verify. Legacy `lattice-key:v1:` codes are
   raw unencrypted seeds and should be replaced with v2 backups.
9. **Treat groups as point-to-point fan-out.** Members see the full member list,
   there is no MLS-style membership or ordering, no post-creation membership UI,
   and no cryptographic revocation.
10. **Protect release signing.** Any in-app update accepted by the published
    debug-signed v2.4.0 app must match that certificate unless users perform a
    planned manual migration; the v2.4.1 source's release tasks require external
    private keystore material and never fall back to debug signing. No release
    keystore or certificate rotation/migration has been performed; verify
    published SHA-256 values independently. Older builds (through v2.2.1)
    require a one-time manual install before in-app updates work.
11. **Do not assume background delivery.** Keep the app available for critical
    transfers or plan for later opportunistic delivery.
12. **Do not over-trust profile freshness.** Signed revisions reject local
    rollback, unsigned downgrade after the first signed profile, and content
    substitution, but there is no key-transparency log or cross-device ordering;
    verify identity changes through an out-of-band channel.

---

**Related:** [System architecture](ARCHITECTURE.md) ·
[Testing and validation](TESTING.md) · [Project overview](../README.md)
