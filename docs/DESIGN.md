# Lattice — Obsidian Grid

Obsidian Grid is the Android application's visual system. It treats Lattice as a
purpose-built private communication network rather than a conventional internet
messenger with a dark theme.

## Principles

- **Black is the foundation.** The conversation canvas is true `#000000`.
- **Geometry is the structure.** Layouts follow an 8 dp spacing rhythm; in-app
  icons use standard Material outlined vector icons on the 24 dp grid while
  topology markers and frames stay square-edged to match the grid. Avatars are
  the deliberate exception: circular initials discs with a ringed presence dot.
- **Gradient is the identity.** One warm gradient identifies the logo, selected
  destinations, primary actions, and important progress. It is not a surface fill
  for ordinary content.
- **Outline icons are the language.** Inactive controls remain open and quiet.
  Active controls retain their internal negative space.
- **Minimalism is the experience.** Spacing, type, and hairlines establish
  hierarchy before cards or containers are introduced.

## Color tokens

Obsidian Grid renders one semantic palette in two appearances: **Obsidian**
(true black) and **Daybreak** (true white). Structure, geometry and the single
warm gradient stay identical; only the ink inverts. The user selects System,
Light or Dark under **Settings → Appearance**; the choice persists in
`lattice_prefs`, and switching cross-fades every token over 560 ms.

| Token | Obsidian (dark) | Daybreak (light) | Use |
| --- | --- | --- | --- |
| Canvas | `#000000` | `#FFFFFF` | Main screens and conversation background |
| Panel | `#0B0B0E` | `#F6F6F8` | Navigation, composer, and recessed panels |
| Surface low / mid | `#101014` / `#111115` | `#F3F3F6` / `#EDEDF1` | Elevated surfaces and incoming bubbles |
| Border | `#242429` | `#E2E2E8` | Structural hairlines |
| Text primary | `#F5F5F5` | `#101014` | Names, message content, and primary values |
| Text secondary | `#85858F` | `#575763` | Supporting copy and inactive controls |
| Presence | `#72D6A0` | `#17875A` | Connected and delivered states (deepened on white) |
| Danger | `#FF746C` | `#C9372C` | Expired or failed delivery |
| Outgoing bubble | `#0B0B0E` | `#FFFFFF` | Always paired with the fine gradient edge |

The official gradient is:

```text
#FFE36A → #FFB13B → #FF7A24 → #FF541D
```

In Daybreak the yellow end is nudged deeper (`#FFC53D → #FFA021 → #FF7A24 → #FF541D`)
so gradient-tinted icons and progress stay legible on white; it is still the
same warm identity. `LatticeColors` exposes the active palette as snapshot
state and `LatticeTheme` interpolates every token with `animateColorAsState`,
publishing the animated palette through `SideEffect` and on lifecycle resume.
`LatticeType` styles carry no baked colors: text inherits `LocalContentColor`
(or an explicit token) so switching appearance never leaves stale ink behind.

Presence remains green so a transport state does not compete with brand actions.
Queued and waiting states use warm orange. Every state is also represented by an
icon or text label; color is never the only carrier of meaning.

## Icon behavior

In-app actions, settings rows, toggles, and navigation use industry-standard
Material outlined vector icons (`Icons.Outlined.*`, with the auto-mirrored
variants for directional actions) so their meaning is immediately familiar.
`LatticeIcons.kt` maps every `LatticeGlyph` to one of those vectors; new icons
should resolve to an existing Material outline rather than introducing a
bespoke drawn glyph.

- **Inactive:** outlined Material vector in neutral ink (`TextSecondary` at
  reduced opacity). Only the selected destination receives the gradient.
- **Active / branded:** the same vector silhouette receives the official
  gradient tint with a subtle warm selection surface. Active navigation keeps a
  matched outline family, with the gradient marking selection.
- **Pressed:** a short color/scale transition and existing platform haptics.
- **Disabled:** low-contrast neutral gray at reduced opacity.
- **Branding:** the in-app mark uses the supplied transparent asset
  `no_bg_appicon` (`assets/app logo/no_bg_appicon.png`, copied to
  `drawable-nodpi/no_bg_appicon.png`). It renders with a fully transparent
  background in the Chats header and inside a canvas-colored tile on the About
  page, so that tile is true black in Obsidian and true white in Daybreak.
  The launcher foreground is also transparent; the adaptive background follows
  the resolved appearance (`#000000` dark / `#FFFFFF` light) via the
  `LauncherDark` / `LauncherLight` activity-aliases and `LatticeLauncherIcon`.
  Do not draw a bespoke logo or reuse the logo as an action icon.

## Shape and spacing

- Use the 8 dp layout rhythm for page and section alignment; 4 dp may be used for
  internal optical adjustments.
- Standard icon size: 24 dp. Standard interactive target: 48 dp.
- Cards: 12 dp radius. Small panels: 8 dp. Buttons: 10 dp.
- Message bubbles: 16 dp with a 4 dp sender-side corner.
- Bottom sheets (New Message): 26 dp top corners with a centered drag handle.
- Avatars: circular initials discs, 46–48 dp, with a 2 dp tick presence dot in
  the canvas color for connected peers. Status dots remain circular; avoid
  circular containers around every action.
- Use separators instead of nesting every row in a bordered card.

## Screen rules

### Onboarding and local profile

First launch shows a full-screen, swipeable introduction (`OnboardingScreen`)
built on a `HorizontalPager` with page indicators:

1. **What Lattice is** — a calm overview of private, server-free messaging.
2. **How it works** — nearby Bluetooth delivery, store-and-forward, and delivery
   states explained in plain language.
3. **Create your identity** — a circular photo picker (camera or gallery), a
   display-name field, an about line, and the generated Lattice ID
   (`LT-XXXX-XXXX-XXXX`). The primary action is gradient-filled and disabled until
   a name is entered.

On completion the profile is stored locally (`lattice_profile`) and the app opens
Chats. The avatar, name, about line, and ID are editable later from the profile
row in Settings; onboarding is shown whenever the stored profile is not marked
complete. Input labels and typed text explicitly use `TextPrimary` so fields stay
legible in both Obsidian and Daybreak. Saving a profile allocates a monotonic
`profile_revision` and signs canonical `mesh/profile/v1` bytes (in the
v2.4.1 source); it also sends a compact sealed profile envelope
carrying the avatar thumbnail, so known peers can show the photo in contact info
and chat headers while verifying revision freshness.

### Chats

The transparent Lattice mark and wordmark establish identity. The top-right
actions are a refresh button that re-scans for peers and shows a spinner while
refreshing, followed by the standard gear that opens Settings; the mesh network
card opens the Network destination. Search and mesh status use one recessed
panel each.
Conversation rows use the contact's chosen profile photo when known, otherwise a
circular initials avatar, with name, preview, delivery, and time; telemetry
remains one level deeper. Rows are ordered by the newest renderable or control
activity, so a message, reaction, edit or delete moves that conversation upward.
Pinned chats and groups keep a small pin mark and sort above unpinned rows.
Long-press opens the WhatsApp-style management sheet: contact/group info,
pin/unpin, clear chat history, or delete chat.

The bottom bar carries four primary destinations only: Chats, People, Network,
Groups. Settings is a system surface reached from the Chats gear, never a tab.

The gradient compose FAB opens the **New Message** bottom sheet instead of
jumping to People. The sheet has a drag handle, title, circular search field,
a groups list, and device/contact rows showing circular avatars, presence dot,
availability line, last-message hint, and a status pill. Selecting a device
opens its conversation directly; selecting a group opens that group's own
thread; the "New group" row closes the sheet and opens the create-group form.

### Groups

The Groups tab lists every group the user belongs to. The built-in
`Operation Alpha` mesh broadcast group sits alongside locally created groups,
each rendered as a card with its own latest-message preview and delivery
progress (members this device has seen receive the message). The pinned
`New group` card opens a bottom sheet with a group-name field and selectable
discovered devices; `CREATE GROUP` requires a name and at least one device.
The same creation flow is reachable from New Message.

Groups and their per-group message logs are stored locally by
`LatticeGroupStore` (`lattice_groups` SharedPreferences) using member Ed25519
keys, so every group keeps its own chat and member list across restarts.
Creating a group sends a sealed `groupcreate` control envelope to every selected
member, so their device adds the group immediately before any message is sent.
Group messages fan out as sealed `groupchat` envelopes carrying the group id,
name, and full member list; member devices recreate the group when needed and
file the unwrapped inner body in that group's thread, never in the personal
conversation, and incoming group messages show the sender's profile name.
Delivery confirmation per group message is derived from the per-member outgoing
message ACK state.

### Contact and group info

Tapping the conversation header opens a dedicated info screen styled like the
rest of Obsidian Grid: a large circular avatar, display name, about line,
Lattice ID with copy action, safety number and verification state for contacts,
a MESSAGES / PHOTOS & GIFS / shared-media summary, and direct actions (message,
verify, copy ID, disconnect where relevant). Group info shows the group name,
member count, copyable group ID, message count, and the member list. Both screens
are pushed on the navigation stack so system Back returns to the exact conversation.

### Conversation

The canvas follows the active theme (true black in Obsidian, true white in
Daybreak). Incoming messages use a subtle neutral surface. Outgoing messages
use the opposite canvas ink with a fine gradient edge. Delivery is a small icon
beside the timestamp, while its accessible label preserves the full transport
meaning. The send action uses the official gradient.

The composer exposes a single attach toggle that expands into a compact panel
for **Camera**, **Photos**, **Location**, and **Live location**, next to the
**Emoji** and **GIF** panels. Panels are recessed surfaces with the same hairline
and radius language rather than modal dialogs.

- **Photos** render as rounded, aspect-correct images inside the bubble with an
  optional caption beneath, sized to fit the bubble width.
- **GIF stickers** render as animated, rounded sticker tiles from the offline
  catalog; the animation respects Remove animations.
- **Emoji-only messages** scale up (up to 48 sp for one to three emoji) while
  prose stays at body size.
- **Location bubbles** show coordinates or a label with an Open in Maps action;
  live locations show a countdown and update in place as new position envelopes
  arrive, ending after 15 minutes.
- **Reactions** open from a long-press action sheet with the eight standard
  emoji, Copy, Edit (own text messages) and Delete. Existing reactions appear as
  small pill chips under the bubble; tapping the same emoji again removes it.
  Edits and deletes are sealed control envelopes and are folded back into the
  original bubble on every device. Control envelopes never create bubbles; the
  chat-list preview still shows quiet activity such as “Reacted ❤️ …”.
- **Photos** open a full-screen viewer on tap. The viewer is immersive black,
  supports pinch zoom, one-finger pan and double-tap 1x/2.5x zoom, and closes on
  a tap outside the zoomed content.

### QR scanner

The scanner is always a dark camera surface, independent of the app theme, and
sits in `LatticeTheme(darkTheme = true)`. The camera preview fills the screen;
four scrim panes dim everything outside a rounded square aperture. Gradient
corner brackets breathe gently, an animated gradient scan line sweeps the
aperture (respecting Remove animations), and a detection turns brackets and the
center pulse green. Top chrome holds the back circle, `IN-PERSON VERIFICATION`
eyebrow / `Scan QR` title, and flashlight toggle; a bottom instruction card
states the privacy contract. CameraX + ML Kit handling, permission request, and
the `EXTRA_SCAN_RESULT` contract are unchanged. A successful scan now keeps the
verification dialog but adds **Open chat**: when the peer's signed beacon has
already supplied its X25519 key, the direct thread opens immediately; otherwise
Lattice remembers the scanned key and opens the thread as soon as the peer is
discovered.

### Network

The topology uses a 32 dp coordinate grid, square signal-distance frames, diamond
nodes, and square packet indicators. Connected, nearby, and cached nodes retain
distinct labels and line styles. Selecting a node still exposes identity, signal,
last-seen, and messaging actions.

When no nodes are discovered the canvas shows a single calm empty state: a radar
icon, the centered “No nearby devices” title, and a short hint to keep Bluetooth
on and bring another device within range; the bottom status strip keeps scanning
and offers Scan again. The warm diamond/radar registration mark and radar sweeps
are drawn only when there is at least one node, so an empty network never shows
stray geometry over the copy. Radar animations are also gated by visibility and
Android's Remove animations setting.

### Settings

Settings is a full-screen system surface reached from the Chats gear, never a
tab. Its header contains only the back action and title (no brand mark), and
sections use plain labels with hairlines rather than numbered prefixes:
Profile, Backup, Appearance, Security, Routing & Power, optional Convergence
Layers, Maintenance, and an About row. Rows use standard outlined icons and
separators rather than individual cards. Gradients mark QR verification,
active emergency mode, and enabled convergence layers. Backup exposes explicit
**Back up data** and **Restore backup** document-picker actions for profile,
media, groups, reactions, pins and history; identity private keys and recovery
codes are never included. **Security** contains **Identity &amp; keys**, whose
self-identity card offers **Copy QR**, **Backup keys** and **Restore keys** beside
the fingerprint, plus a storage note stating that the database is encrypted
at rest with SQLCipher and identity seeds are protected by Android Keystore.
There is no forward secrecy or group key ratchet yet.

**Appearance** offers System / Light / Dark as a segmented selector; every token
cross-fades between the Obsidian and Daybreak palettes, and the launcher icon
background is switched to match the resolved appearance. Incoming messages use a
separate high-priority notification channel with a theme-matched dark/light
mark, the sender as title, the message preview as body, and a deep link into
that conversation. Reactions, edits, deletes, profile updates and live-location
pings are control envelopes and do not alert.

**About Lattice** is a separate page pushed from the Settings row. It shows a
hero app-icon tile (transparent mark on `Canvas` — true black in Obsidian,
true white in Daybreak), the name, version/build (`BuildConfig.VERSION_NAME` /
`VERSION_CODE`), a short product description, Transport / Account facts, and
the in-app update controls described below.

**App updates** lives on the dedicated About page and runs entirely in-app:

- `UpdateManager.kt` fetches a JSON manifest (`versionCode`, `versionName`,
  `apkUrl`, required 64-hex `sha256`, `sizeBytes`, optional `notes`) from
  `BuildConfig.UPDATE_MANIFEST_URL`. Since v2.3.0 the default is
  `https://github.com/PrathamWankhade/Lattice/releases/latest/download/update.json`,
  overridable at build time with
  `-Plattice.updateManifestUrl=https://…` or the environment variable
  `LATTICE_UPDATE_MANIFEST_URL`; when blank, manual Check reports that no
  channel is configured and no automatic startup check runs.
- Manifest and package URLs must be HTTPS; plain HTTP is accepted only for
  `localhost`, `127.0.0.1`, `::1`, and the Android emulator host alias
  `10.0.2.2`. Redirects are followed manually (up to five) and every hop is
  re-validated. The manifest response is capped at 64 KiB, the APK at 200 MiB,
  and `notes` is rejected above 2,000 characters.
- When a newer `versionCode` exists, the APK streams to an app-private `.part`
  file under internal `filesDir/updates` (not external or shared storage), with
  progress shown in the update row. The updater enforces `sizeBytes` against
  `Content-Length` and the written bytes, verifies SHA-256, and requires the
  archive's package name (`mesh.app`), `versionCode`, and signing certificate
  set to match the manifest and the installed app before anything is handed
  off. Rejected or incomplete packages are deleted, and failures are logged
  under `LatticeUpdater`.
- Only a verified package is exposed through the app's own `FileProvider`
  (`${applicationId}.updates`, `res/xml/update_paths.xml`) with a temporary read
  grant and opened via `ACTION_VIEW` with the system package installer; no
  browser or GitHub handoff. Missing “install unknown apps” permission opens
  the system grant page and the row reports `PermissionRequired` until Install
  is tapped again.
- Automatic startup updates (default on, persisted) run a quiet check shortly
  after launch and download automatically when an update exists. Turning
  **Automatic updates** off skips the launch check and automatic download;
  manual Check stays available. Silent check failures (including offline devices
  or a missing published manifest) leave the previous UI state and do not show
  an error banner. Manual CHECK/UPDATE/RETRY and the progress/error row are
  always available on the About page.

**Identity &amp; keys** on the Security screen offers **Copy QR**, **Backup
keys**, and **Restore keys**. In the v2.4.1 source, **Backup keys**
prompts for a non-empty passphrase (with confirmation and masked fields) and
writes a passphrase-encrypted
`lattice-key:v2:pbkdf2-sha256-aes-256-gcm:<iterations>:<salt_hex>:<nonce_hex>:<ciphertext_hex>`
code (PBKDF2-HMAC-SHA256 default 120,000 iterations, 10,000–300,000 accepted;
16-byte salt, 12-byte nonce, AES-256-GCM with 128-bit tag and AAD
`lattice-key:v2`) to the clipboard, marking it sensitive on Android 13+ where
supported and reporting that it should be treated like a private key. **Restore
keys** accepts a pasted/typed v2 code plus its passphrase or a legacy
`lattice-key:v1:<64-hex-ed25519-seed>:<64-hex-x25519-seed>` code (whitespace
ignored, all-zero seeds rejected). Invalid/malformed input, a wrong passphrase,
or tampered fields are rejected with an invalid-code/passphrase notice and leave
the current identity unchanged. On confirmation, restore tears down the node,
runs `IdentityChangeWipe` to remove the database and sidecars, identity-scoped
profile/peer/group/chat preferences and sidecars, app-private media/files/caches,
and wrapped Keystore blobs/key (preserving only
`lattice_profile/onboarded_v2`), then rebuilds with the restored seeds. Contacts
must re-verify the restored key, and the backup JSON export never includes
identity keys.

## Navigation and back

Navigation is a real stack (`List<LatticeDestination>` in `LatticeApp`). The
chosen primary tab stays at the root; Settings, About, Identity &
Provisioning, Logs, Custody, and node/group threads are pushed on top. System
Back, the predictive back gesture (`enableOnBackInvokedCallback="true"`), and
in-screen back arrows pop exactly one entry, so Settings → Identity → Back
returns to Settings with its scroll position intact, and a thread opened from
Groups returns to the Groups tab. Open overlays/sheets dismiss first; only at
the Chats root does Back fall through to the host activity. Other primary tabs
fall back to Chats.

## Accessibility and motion

- Preserve 48 dp primary touch targets and Android font scaling.
- Do not encode delivery or presence with color alone.
- Decorative grid pulses and the QR scan sweep respect Android's **Remove
  animations** setting.
- Reduced motion changes navigation without animated paging, and screen/sheet
  transitions collapse to instant swaps.
- Message content and transport state never depend on an animation completing.
- Motion matrix (`LatticeMotion`): 340 ms card open, 380 ms screen transitions
  (horizontal push for admin/thread, vertical rise for primary, fluid exit for
  leaving screens), 360 ms bottom sheets, 260 ms status/color mutations, 560 ms
  theme cross-fade, elastic press spring on buttons/FAB, inertial fling spring
  for swiped rows, all using `FluidEase` `cubic-bezier(0.22, 1, 0.36, 1)`.
- `LatticeMotion.ElasticSqueeze` is tuned to damping ratio 0.92 and stiffness 440
  so presses feel responsive with one soft settle instead of repeated bounce.
- A changed activity republishes the animated palette (and system-bar ink) on
  `ON_START`/`ON_RESUME` so returning from the always-dark scanner never leaves
  the host screen with mixed palette state.

## Screen gallery

These are original physical-device captures from the Android validation runs,
stored unmodified in [`screenshots/`](screenshots).

| Screen | Screen | Screen |
| --- | --- | --- |
| <img src="screenshots/chats-dark.png" alt="Chats inbox in Obsidian" width="230"><br><sub>Chats · Obsidian</sub> | <img src="screenshots/network-light.png" alt="Network empty state in Daybreak" width="230"><br><sub>Network empty state · Daybreak</sub> | <img src="screenshots/identity-keys.png" alt="Identity and keys screen" width="230"><br><sub>Identity &amp; keys</sub> |
| <img src="screenshots/groups-dark.png" alt="Groups tab in Obsidian" width="230"><br><sub>Groups</sub> | <img src="screenshots/rich-composer.png" alt="Expanded rich attachment composer" width="230"><br><sub>Rich composer</sub> | <img src="screenshots/group-thread.png" alt="Group conversation thread" width="230"><br><sub>Group conversation</sub> |
| <img src="screenshots/contact-info.png" alt="Contact info screen" width="230"><br><sub>Contact info</sub> | <img src="screenshots/create-group.png" alt="Create group bottom sheet" width="230"><br><sub>Create group · v2.2.1</sub> | <img src="screenshots/group-info.png" alt="Group info screen" width="230"><br><sub>Group info</sub> |
| <img src="screenshots/profile.png" alt="Profile editor with local avatar photo" width="230"><br><sub>Profile with avatar</sub> | <img src="screenshots/onboarding.png" alt="Onboarding how it works page" width="230"><br><sub>Onboarding · How Lattice works</sub> | <img src="screenshots/settings-dark.png" alt="Settings screen in Obsidian" width="230"><br><sub>Settings · Obsidian</sub> |

## Implementation

| File | Responsibility |
| --- | --- |
| `android/app/src/main/java/mesh/ui/lattice/LatticeTheme.kt` | Color, typography, shape, motion, and shared primitives |
| `android/app/src/main/java/mesh/ui/lattice/LatticeIcons.kt` | `LatticeGlyph` → Material outlined vector mapping, gradient tint, `no_bg_appicon` brand mark wrapper, and canvas-backed app-icon badge |
| `android/app/src/main/res/drawable-nodpi/no_bg_appicon.png` | Transparent `no_bg_appicon` mark copied from `assets/app logo/no_bg_appicon.png` (`no_bg_icon.png`) |
| `android/app/src/main/java/mesh/ui/lattice/LatticeLauncherIcon.kt` | Syncs `LauncherDark` / `LauncherLight` aliases with the resolved appearance |
| `android/app/src/main/res/mipmap-anydpi-v26/ic_launcher_{dark,light}(_round).xml` | Adaptive launcher icons with true-black / true-white backgrounds and transparent foreground |
| `android/app/src/main/java/mesh/ui/lattice/LatticeComponents.kt` | Brand header, navigation, buttons, status, and delivery |
| `android/app/src/main/java/mesh/ui/lattice/LatticeApp.kt` | Root shell: real back stack, tab pager, overlays and group routing |
| `android/app/src/main/java/mesh/ui/lattice/InboxScreen.kt` | Chats |
| `android/app/src/main/java/mesh/ui/lattice/ThreadScreen.kt` | Conversation, rich composer panels, photos, GIFs, emoji, location, reactions |
| `android/app/src/main/java/mesh/ui/lattice/ChatContentViews.kt` | Photo bubble, animated GIF sticker, location card, reaction pills |
| `android/app/src/main/java/mesh/ui/lattice/LatticeChatPayload.kt` | Payload codec, emoji/GIF catalogs, media store, reaction store, location helper |
| `android/app/src/main/java/mesh/ui/lattice/OnboardingScreen.kt` | First-run swipeable intro and identity creation |
| `android/app/src/main/java/mesh/ui/lattice/LatticeProfile.kt` | Local profile prefs (including monotonic `profile_revision`), Lattice ID derivation, bitmap/EXIF helpers |
| `android/app/src/main/java/mesh/ui/lattice/LatticeProfileSigning.kt` | Canonical `mesh/profile/v1` profile bytes, SHA-256 content digest, and JNA binding helpers for profile sign/verify |
| `android/app/src/main/java/mesh/ui/lattice/ProfileScreen.kt` | Edit display name, about line, and avatar |
| `android/app/src/main/java/mesh/ui/lattice/ContactInfoScreen.kt` | Contact details, ID, safety number, media counts, actions, and group info |
| `android/app/src/main/java/mesh/ui/lattice/RadarScreen.kt` | Network topology and empty state |
| `android/app/src/main/java/mesh/ui/lattice/SettingsDrawer.kt` | Full-screen Settings surface (unnumbered sections, Appearance, About entry) |
| `android/app/src/main/java/mesh/ui/lattice/AboutScreen.kt` | Dedicated About page with theme-aware app icon, version/build and update controls |
| `android/app/src/main/java/mesh/ui/lattice/LatticeGroups.kt` | Local group model, per-group message persistence, and summary labels |
| `android/app/src/main/java/mesh/ui/lattice/GroupsScreen.kt` | Groups list, per-group cards, and create-group bottom sheet |
| `android/app/src/main/java/mesh/ui/lattice/UpdateManager.kt` | HTTPS/GitHub manifest check, bounded in-app APK download to internal `filesDir/updates`, size and SHA-256 checks, package name/version/signing-certificate verification, and installer handoff |
| `android/app/src/main/java/mesh/ui/lattice/RecoveryCode.kt` | Passphrase-encrypted `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:...` encoding/parsing with iteration bounds, plus legacy `lattice-key:v1:<64-hex-ed25519>:<64-hex-x25519>` import (whitespace ignored, zero seeds rejected) |
| `android/app/src/main/java/mesh/transport/IdentityChangeWipe.kt` | Complete identity-change wipe of database/sidecars, identity-scoped preferences/sidecars, app-private files/caches, and wrapped Keystore blobs/key; preserves `lattice_profile/onboarded_v2` |
| `android/app/src/main/java/mesh/ui/lattice/IdentityScreen.kt` | Self identity QR/fingerprint, **Copy QR** / **Backup keys** (passphrase prompt) / **Restore keys** (v2 passphrase or legacy v1) dialog, configurable trust rows, and destructive **Reset identity** |
| `android/app/src/main/java/mesh/ui/lattice/NewMessageScreen.kt` | New Message bottom sheet (search, avatars, group list, new-group action) |
| `android/app/src/main/java/mesh/ui/QrScannerActivity.kt` | CameraX + ML Kit scanner with Compose Obsidian overlay |
| `android/app/src/main/res/xml/update_paths.xml` | FileProvider paths for downloaded update packages |
| `android/app/src/main/res/xml/network_security_config.xml` | HTTPS-only update traffic (debug loopback aliases allowed) |

Presentation changes must not alter BLE transport, routing, identity, custody, or
message-delivery behavior.
