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
- [Sealed-sender boundary](#sealed-sender-boundary)
- [Metadata and traffic analysis](#metadata-and-traffic-analysis)
- [Threat model](#threat-model)
- [Storage and platform security](#storage-and-platform-security)
- [Delivery and acknowledgement semantics](#delivery-and-acknowledgement-semantics)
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

These mechanisms protect specific parts of the system. They do not make a
compromised endpoint trustworthy, hide all network metadata, or guarantee delivery.

## Cryptographic building blocks

| Primitive | Role in Lattice |
| --- | --- |
| **Ed25519** | Persistent device identity, presence signatures, and inner-message signatures |
| **X25519** | Ephemeral-to-recipient key agreement for sealed messages |
| **BLAKE3** | Key derivation, destination hints, safety-number derivation, and deterministic identifiers |
| **ChaCha20-Poly1305** | Authenticated encryption of the inner envelope |
| **SQLCipher** | Optional encrypted SQLite persistence for bundle and protocol state |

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
| Adversary jams Bluetooth or refuses relay service | Not preventable by message cryptography | Delivery is opportunistic, not guaranteed |
| Global observer analyzes contacts and timing | Current design does not provide strong traffic-analysis resistance | Treat metadata exposure as part of the risk model |

## Storage and platform security

The SQLCipher store applies its encryption key before reads and configures WAL,
synchronous mode, and foreign keys per connection. Relay storage is bounded and
expired bundle state is pruned.

The storage design expects the 256-bit database key to be wrapped by a
non-exportable AES key in Android Keystore or an equivalent platform facility.
This distinction matters:

- Android Keystore/StrongBox and Apple Secure Enclave do not directly hold this
  application's Ed25519/X25519 identity keys.
- Hardware-backed wrapping protects key material at rest; it does not prevent a
  running, compromised application process from using decrypted state.
- Device backups, screenshots, notifications, accessibility services, malware, and
  unlocked-device access require separate operating-system and user controls.

A production deployment should verify the exact key-storage path on every supported
Android version rather than assuming that a platform API implies a complete threat
solution.

### Local profile, media, and location

The name, about line, and avatar entered during onboarding are local data stored
in app-private SharedPreferences and files. The avatar file never leaves the
device. When the profile is saved, the display name is included in signed
link-local presence beacons and the name/about pair is sent once as a sealed
profile envelope to known peers, so their contact sheet can show the update.
Relays still see only outer routing metadata; peers attribute the update to the
sealed sender's Ed25519 identity. Contact info derives a peer's Lattice ID from
that key and shows a local default about line until a profile arrives.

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

v2.1.0 disables Android auto-backup (`allowBackup=false`) and excludes app data
from cloud backup and device-to-device transfer. The only export path is an
explicit Settings action that writes a user-chosen JSON file through the system
document picker. That file can contain the profile, avatar, chat photos, groups,
reactions, pin/delete metadata and message history, so users should treat it as
sensitive and store it where the platform protects it. Identity private keys are
not included. Uninstalling Lattice removes its app-private database, preferences
and media; a backup must be restored manually after reinstall.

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

## Denial-of-service considerations

Lattice includes several resource controls:

- per-link token buckets;
- bounded relay storage and eviction;
- anti-entropy exchange instead of unrestricted flooding;
- deterministic receipt identifiers;
- Bloom false-positive recovery probes; and
- age and hop expiry.

These controls reduce accidental overload and straightforward abuse, but they do
not eliminate denial of service. A nearby adversary can still jam radio channels,
advertise malformed or excessive traffic, force repeated reconnects, or discard
bundles. Rate limits and resource budgets should be evaluated against real-device
capacity before deployment.

## Operational recommendations

1. **Verify important contacts in person.** Do not rely on TOFU alone for sensitive
   conversations.
2. **Protect the endpoint.** Use a strong device lock, current OS updates, disk
   encryption, and minimal unnecessary app permissions.
3. **Treat delivery as transport evidence.** Do not interpret it as a read receipt.
4. **Expect metadata exposure.** Avoid assuming that sealed sender hides proximity,
   contact timing, or traffic volume.
5. **Plan for loss and delay.** DTN delivery is opportunistic; critical operations
   need an independent confirmation channel where appropriate.
6. **Test the real deployment.** Device-specific BLE behavior, background limits,
   and physical security can differ substantially from simulator results.
7. **Review changes cryptographically.** Protocol, identity, envelope, and storage
   changes deserve focused review and regression tests before release.

---

**Related:** [System architecture](ARCHITECTURE.md) ·
[Testing and validation](TESTING.md) · [Project overview](../README.md)
