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
| Relay isolation | Relays route outer headers and ciphertext without decrypting inner messages |
| Recipient binding | Recipient information is checked inside the ciphertext |
| Rich content protection | Photo thumbnails, coordinates, GIF IDs, emoji, and reactions travel inside the same sealed envelopes |
| Local data minimization | Profile, full photos, and reactions stay in app-private storage; media is re-encoded to strip EXIF |
| Location consent | Coordinates are shared only after a per-action permission request and live sharing expires after 15 minutes |
| Local retention control | Bundle age/hop expiry, storage caps, and eviction limit stale relay data |
| Replay resistance (limited) | Packet IDs are deduplicated in `seen_packets` for the retention horizon; there is no full replay or anti-abuse protocol |
| Identity recovery | Explicit offline recovery code restores raw Ed25519/X25519 seeds after wiping the local database, peers, trust state, and queued bundles |
| In-app updates | HTTPS manifest and APK, bounded download, mandatory SHA-256/size, and package/version/signing-certificate verification before installer handoff |

These mechanisms protect specific parts of the system. They do not make a
compromised endpoint trustworthy, hide all network metadata, or guarantee delivery.

## Cryptographic building blocks

| Primitive | Role in Lattice |
| --- | --- |
| **Ed25519** | Persistent device identity, presence signatures, and inner-message signatures |
| **X25519** | Ephemeral-to-recipient key agreement for sealed messages |
| **BLAKE3** | Key derivation, destination hints, safety-number derivation, and deterministic identifiers |
| **ChaCha20-Poly1305** | Authenticated encryption of the inner envelope |
| **Bundled SQLite** | Plain app-private persistence for identity seeds, peers, messages, seen IDs, and relay bundles; no SQLCipher or Keystore wrapping |

Each sealed envelope generates a fresh ephemeral X25519 key pair from `OsRng`, a
fresh random 96-bit ChaCha20-Poly1305 nonce, and a per-packet UUIDv7 packet ID.
The associated data binds the ciphertext to `packet_id`, `dest_hint`, and
`packet_type`; the inner signed header binds the sender keys, recipient key,
creation time, content type, and body length. Relays store and reconcile using
the outer packet ID; `seen_packets` deduplication is bounded by the same
retention horizon as bundles (`max_bundle_age_secs`), so replay protection is a
finite-window duplicate filter, not a strong anti-replay or anti-flooding
service. There is no symmetric session ratchet: the recipient's static X25519
key and sender's long-term Ed25519 key make compromise of an identity seed
retroactively damaging for captured payloads.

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

- Identity keys are generated on first run (`Identity::generate`) and persisted as
  raw 32-byte Ed25519 and X25519 seeds in the `local_identity` table of the
  app-private SQLite database. They are not generated, stored, or wrapped by
  Android Keystore/StrongBox and are not encrypted by the application.
- **Backup keys** copies `lattice-key:v1:<64-hex-ed25519-seed>:<64-hex-x25519-seed>`
  to the Android clipboard. Clipboard contents can be read by keyboards, clipboard
  managers, and other apps with clipboard access; treat the code exactly like the
  private key, store it offline, and clear the clipboard afterward.
- **Restore keys** parses the code and rejects malformed input without changing
  the current identity. On success it tears down the service node, deletes
  `mesh_relay.db` and its `-wal`/`-shm` siblings, clears in-memory peer/message/
  queue state, and reopens a node seeded with the supplied pair through
  `onebit_mesh_node_open_with_seeds`. Peers, verification state, database-backed
  message history, and queued bundles belong to the replaced identity and are
  intentionally lost; contacts must re-verify the restored key. Local
  SharedPreferences (profile, groups, chat metadata) and media files such as
  avatars and photos are not deleted by the identity wipe.
- A recovery code is unauthenticated raw key material: anyone who possesses it
  can impersonate that identity, decrypt future traffic addressed to it, and
  decrypt captured payloads encrypted to that static identity key. There is no
  passphrase-based wrapping or hardware-backed recovery.
- **Reset identity** uses the same teardown/wipe path and generates fresh keys.
  There is no scheduled rotation, revocation broadcast, or key-transparency
  mechanism; removing or re-verifying a contact is local state only. Previously
  captured traffic remains decryptable if the old static identity key leaks.
- **Crash recovery:** restore/reset deletes the database before rebuilding the
  node. A crash or rebuild failure between those steps can leave the node
  unstarted or, on a later normal launch against an absent identity row, generate
  a fresh identity. Restoring an old identity then requires its recovery code;
  queued data is not atomically preserved or restored. SQLite WAL handles normal
  process crashes, not this explicit teardown window.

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
- approximate proximity inferred from Bluetooth signal behavior; and
- delivery patterns inferred by repeatedly observing contacts.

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
| Attacker obtains a recovery code or clipboard contents | Full identity impersonation and decryption of traffic sealed to that identity | Treat the code as the private key; clipboard managers and keyboards are in the exposure surface |
| Attacker compromises the update manifest host TLS | Can alter manifest fields, but cannot install an APK signed by a different key | Package/signing-certificate verification against the installed app is the second barrier |
| Adversary jams Bluetooth or refuses relay service | Not preventable by message cryptography | Delivery is opportunistic, not guaranteed |
| Global observer analyzes contacts and timing | Current design does not provide strong traffic-analysis resistance | Treat metadata exposure as part of the risk model |

## Storage and platform security

Lattice stores relay/protocol state and local identity in a plain SQLite database
at the app's private `databases/mesh_relay.db` (bundled `rusqlite`; WAL mode,
`synchronous=NORMAL`, `foreign_keys=ON`, and a busy timeout on every open).
Relay storage is bounded, expired bundles are pruned, and `seen_packets` is
pruned on the same retention horizon. There is **no SQLCipher**, no
application-level field or database encryption, and no Android Keystore/StrongBox
wrapping: Ed25519/X25519 identity seeds, peers, messages, and queued bundles are
plaintext rows in the app-private database. The legacy `keystore_alias` column is
metadata only and is written as `app-private`.

At-rest confidentiality therefore depends on the Android app sandbox, device
lock, and platform file-based/full-disk encryption. Consequences:

- Root access, a compromised OS, or the unlocked app sandbox can read identity
  seeds and history directly. `run-as` works on debug builds, and the published
  APK is debug-signed, so treat it as a development build rather than a hardened
  production distribution.
- Android auto-backup is disabled (`allowBackup=false`, with backup and
  extraction rules excluding app data), but a user-selected Settings backup JSON
  and recovery codes copied to the clipboard remain explicit plaintext exports.
- SQLite WAL protects against ordinary process crashes, not every multi-store
  update: profile/group/preferences, media files, and the database are not
  written in one transaction. Identity restore/reset deletes the database before
  reopening, so a crash in that window leaves the old database unrecoverable
  unless the recovery code was saved.
- There is no hardware-backed key storage, attestation, or keystore wrapping to
  verify on this revision. A production deployment should add platform-backed
  key wrapping with a reviewed migration path rather than assume it exists.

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
about line until a profile arrives. Profile envelopes are authenticated by the
sender's identity key but have no freshness or rollback protection beyond the
local thread/display order.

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
only be recovered if a `lattice-key:v1:` recovery code was saved separately.
Debug-signed APKs can be backed up with `adb`/`run-as` on debuggable builds, so
do not treat the app sandbox as protection against a host that has ADB access.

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
or trigger repeated bounded downloads. The published v2.3.0 APK is signed with
the standard Android debug keystore; future compatible in-app updates must be
signed with the same debug keystore, so protect that keystore accordingly. There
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
downloads. Rate limits, group fan-out, and resource budgets should be evaluated
against real-device capacity before deployment.

## Operational recommendations

1. **Verify important contacts in person.** Do not rely on TOFU alone for sensitive
   conversations.
2. **Protect the endpoint.** Use a strong device lock, current OS updates, and
   disk encryption; remember that Lattice's own database and debug-signed APK
   are not encrypted or hardware-key-wrapped by the app.
3. **Treat delivery as transport evidence.** Do not interpret it as a read receipt.
4. **Expect metadata exposure.** Avoid assuming that sealed sender hides proximity,
   contact timing, or traffic volume.
5. **Plan for loss and delay.** DTN delivery is opportunistic; critical operations
   need an independent confirmation channel where appropriate.
6. **Test the real deployment.** Device-specific BLE behavior, background limits,
   and physical security can differ substantially from simulator results.
7. **Review changes cryptographically.** Protocol, identity, envelope, and storage
   changes deserve focused review and regression tests before release.
8. **Guard recovery codes.** Save any `lattice-key:v1:` code offline like a
   private key, clear the clipboard after use, and remember that restoring wipes
   peers, trust state, database history, and queued bundles; contacts must
   re-verify.
9. **Treat groups as point-to-point fan-out.** Members see the full member list,
   there is no MLS-style membership or ordering, no post-creation membership UI,
   and no cryptographic revocation.
10. **Protect release signing.** Future in-app updates are accepted only when
    signed by the same certificate as the installed app; the current release uses
    the Android debug keystore, so keep it private and verify published SHA-256
    values independently. Older builds (through v2.2.1) require a one-time manual
    install before in-app updates work.
11. **Do not assume background delivery.** Keep the app available for critical
    transfers or plan for later opportunistic delivery.

---

**Related:** [System architecture](ARCHITECTURE.md) ·
[Testing and validation](TESTING.md) · [Project overview](../README.md)
