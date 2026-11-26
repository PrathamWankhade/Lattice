/// WhatsApp-UI-kit design foundation for OneBit.
///
/// The reference screens the kit was lifted from share one language: a
/// single green accent on white, soft off-white chat canvas, rounded
/// message bubbles and pill-shaped controls. This file is that language
/// — the palette every screen reads from, the Material 3 [ThemeData] the
/// app is wired to, and a handful of builder widgets so a screen adopts
/// the style without re-declaring decoration objects inline.
///
/// Deliberately light-only. The kit has no dark variant in the reference
/// imagery, and a half-done dark mode reads worse than none — so
/// `darkTheme` stays exactly where it already is (see
/// `core/theme/app_theme.dart`); this file replaces `theme` only.
library;

import 'dart:ui' show ImageFilter;

import 'package:flutter/material.dart';

// ── Palette ───────────────────────────────────────────────────────

/// Every colour the WhatsApp-UI-kit screens draw with.
///
/// Screen code references these tokens instead of literal `Color(...)`
/// values so the palette can be re-tuned in one place, and so a literal
/// in a screen is a signal that a token is missing rather than a style
/// decision hiding inside a build method.
class OneBitColors {
  OneBitColors._();

  // ── Accent greens ──────────────────────────────────────────────

  /// The WhatsApp green: top app bar, FABs, selected navigation, unread
  /// badges, primary actions, online dots and outgoing bubbles.
  static const green = Color(0xFF25D366);

  /// Deeper teal-green for pressed/selected states. Resting on [green]
  /// reads as "the same button"; pressed has to be visibly deeper.
  static const greenDeep = Color(0xFF128C7E);

  /// Deepest green, for text and icons that sit on a tinted green tile
  /// where [green] itself would not carry enough contrast.
  static const teal = Color(0xFF075E54);

  /// Disabled green action fill: [green] toned down so the white label
  /// stays legible instead of the usual washed-out grey.
  static const greenDisabled = Color(0xFFB7EFC9);

  /// Plain white, the kit's base surface and the "on green" colour.
  static const white = Color(0xFFFFFFFF);

  /// Fully transparent, kept as a token so the theme never needs a literal.
  static const transparent = Color(0x00000000);

  // ── Surfaces ───────────────────────────────────────────────────

  /// Lists, cards and sheets stay clean white; the kit reserves tinting
  /// for the chat stream.
  static const surface = white;

  /// Chat canvas behind the bubbles — off-white so the incoming bubble's
  /// shadow has something to fall on.
  static const chatBackground = Color(0xFFF0F2F5);

  /// Incoming bubble: white with near-black text and a grey timestamp.
  static const incomingBubble = white;

  /// Outgoing bubble. The reference shows the bright green with white
  /// text, not the classic pale `#DCF8C6` — the palette follows the
  /// reference and keeps [green] itself as the fill.
  static const outgoingBubble = green;

  /// Date separator pill: near-white, so it separates from a white
  /// incoming bubble without a visible line doing it.
  static const dateSeparator = Color(0xFFF7F9FA);

  /// Grey text inside the date separator pill.
  static const dateSeparatorText = Color(0xFF54656F);

  /// Search / message input fill and its hairline border.
  static const inputBackground = Color(0xFFF0F2F5);
  static const inputBorder = Color(0xFFE4E7EB);

  /// Row separators and card outlines.
  static const divider = Color(0xFFE9EDEF);

  /// The incoming bubble's soft shadow — the kit borders nothing; depth
  /// comes from this quiet grey drop.
  static const bubbleShadow = Color(0x14000000);

  // ── Rings, dots, tinted tiles ──────────────────────────────────

  /// Avatar ring: white, 2dp, which lifts a coloured face off the row
  /// background without a border that would darken the light design.
  static const avatarRing = white;

  /// "Online" indicator dot.
  static const online = green;

  /// Soft green and soft grey tiles for card / section list rows.
  static const iconTileGreen = Color(0xFFE8F8EF);
  static const iconTileGrey = Color(0xFFEFF1F3);

  // ── Text ───────────────────────────────────────────────────────

  /// Primary text on light surfaces.
  static const textPrimary = Color(0xFF111B21);

  /// Secondary text, subtitles and meta copy.
  static const textSecondary = Color(0xFF667781);

  /// Timestamps and placeholders — the grey the kit uses everywhere it
  /// needs to say something without shouting.
  static const timestampGrey = Color(0xFF8696A0);

  /// List-row names: near-black, rendered semibold.
  static const nameDark = Color(0xFF111B21);

  /// Bubble body text.
  static const incomingText = Color(0xFF0B141A);
  static const outgoingText = white;

  /// Timestamp inside a green outgoing bubble — white toned down a step
  /// so it sits behind the message instead of beside it.
  static const timestampOnGreen = Color(0xE6FFFFFF);

  // ── Read receipts ──────────────────────────────────────────────

  /// Single tick (sent) and dimmed double tick (delivered).
  static const tickSent = Color(0xB3FFFFFF);

  /// Bright double tick (read) — the only receipt state allowed to burn
  /// white, because it is the one the reader cares about.
  static const tickRead = white;

  // ── Chrome ──────────────────────────────────────────────────────

  /// Top app bar: green band with white content, no elevation.
  static const topAppBar = green;
  static const topAppBarContent = white;

  /// Bottom navigation: white background, grey resting icons/labels,
  /// green selected ones.
  static const bottomNavBackground = white;
  static const bottomNavSelected = green;
  static const bottomNavUnselected = timestampGrey;

  /// Selection wash behind the selected navigation item. A whisper of
  /// green is enough — the kit's navigation reads from the colour of the
  /// icon and label, not from a filled indicator.
  static const bottomNavIndicator = Color(0x1F25D366);

  /// Missed calls render the name in red: a call log only reads as one
  /// when the miss is visible without opening the row.
  static const missedRed = Color(0xFFFF3B30);
  static const missedRedSurface = Color(0xFFFFEBE9);

  // ── Call screens ──────────────────────────────────────────────

  /// Scrim over the blurred call backdrop; keeps white name/subtitle
  /// legible when the source image is bright.
  static const callScrim = Color(0x66000000);

  /// Translucent white circle buttons (speaker / video / mute) — the kit
  /// lets the blurred photo show through instead of using solid grey.
  static const callButton = Color(0x33FFFFFF);
  static const callButtonIcon = white;

  /// Dimming behind dialogs and action sheets.
  static const overlayScrim = Color(0x80000000);
}

// ── Metrics ───────────────────────────────────────────────────────

/// The hard numbers from the kit, in one place.
///
/// Kept next to the palette so a widget builder never carries a magic
/// number and a future re-tune touches one class, not seven files.
class OneBitDimens {
  OneBitDimens._();

  /// Avatar diameter in list rows; the white ring adds
  /// [avatarRingWidth] on each side.
  static const double avatarSize = 48;
  static const double avatarRingWidth = 2;

  /// Green "online" dot on the avatar's bottom-right corner.
  static const double onlineDotSize = 12;

  /// Bubble geometry: generously rounded with the tail-side corner held
  /// nearly square so each bubble points at its owner.
  static const double bubbleRadius = 18;
  static const double bubbleTailRadius = 6;
  static const double bubbleMaxWidth = 280;

  /// Primary action buttons (Done / Send / Accept): green pill, ~50dp.
  static const double buttonHeight = 50;

  /// Pill input geometry and its trailing green action circle.
  static const double inputHeight = 48;
  static const double inputActionSize = 36;
  static const double inputActionIconSize = 18;

  /// Soft-tinted rounded square for icon-led card / section rows.
  static const double iconTileSize = 44;
  static const double iconTileRadius = 12;
  static const double iconTileIconSize = 20;

  /// Fully rounded pill (inputs, buttons, chips, separators).
  static const double pillRadius = 24;

  /// Unread count badge.
  static const double badgeRadius = 10;

  /// Cards, sheets and checkboxes.
  static const double cardRadius = 14;
  static const double sheetRadius = 20;
  static const double checkboxRadius = 4;

  /// Call-screen controls and the blur behind them.
  static const double callButtonSize = 56;
  static const double callEndButtonSize = 64;
  static const double callBlurSigma = 18;
}

// ── Theme ─────────────────────────────────────────────────────────

/// Material 3 [ThemeData] for the WhatsApp-UI-kit look.
class OneBitTheme {
  OneBitTheme._();

  /// The app's single theme: light, green-accented, white surfaces.
  ///
  /// Built from a `#25D366` seed so the generated tonal palette
  /// (ripples, tints, container tones) stays in the same green family,
  /// then the exact brand colours are copied over the seed-derived
  /// ones — a seed's `primary` is deliberately desaturated for
  /// accessibility and is not the WhatsApp green the kit specifies.
  static ThemeData get light {
    final colorScheme =
        ColorScheme.fromSeed(
          seedColor: OneBitColors.green,
          brightness: Brightness.light,
        ).copyWith(
          primary: OneBitColors.green,
          onPrimary: OneBitColors.white,
          primaryContainer: OneBitColors.greenDeep,
          onPrimaryContainer: OneBitColors.white,
          secondary: OneBitColors.teal,
          onSecondary: OneBitColors.white,
          secondaryContainer: OneBitColors.iconTileGreen,
          onSecondaryContainer: OneBitColors.teal,
          tertiary: OneBitColors.greenDeep,
          onTertiary: OneBitColors.white,
          error: OneBitColors.missedRed,
          onError: OneBitColors.white,
          errorContainer: OneBitColors.missedRedSurface,
          onErrorContainer: OneBitColors.missedRed,
          surface: OneBitColors.surface,
          onSurface: OneBitColors.textPrimary,
          surfaceContainerLowest: OneBitColors.surface,
          surfaceContainerLow: OneBitColors.chatBackground,
          surfaceContainer: OneBitColors.surface,
          surfaceContainerHigh: OneBitColors.chatBackground,
          surfaceContainerHighest: OneBitColors.inputBackground,
          onSurfaceVariant: OneBitColors.textSecondary,
          outline: OneBitColors.divider,
          outlineVariant: OneBitColors.inputBorder,
          shadow: OneBitColors.bubbleShadow,
          scrim: OneBitColors.overlayScrim,
          // The seed-derived tint would wash every elevated card pale green;
          // the kit wants flat white cards, so the tint is turned off.
          surfaceTint: OneBitColors.transparent,
        );

    return ThemeData(
      useMaterial3: true,
      brightness: Brightness.light,
      colorScheme: colorScheme,
      scaffoldBackgroundColor: OneBitColors.surface,
      canvasColor: OneBitColors.surface,
      textSelectionTheme: const TextSelectionThemeData(
        cursorColor: OneBitColors.green,
        selectionHandleColor: OneBitColors.green,
      ),
      // Green band, white content, 56dp, no elevation — the reference
      // header is flat colour, not a raised Material bar.
      appBarTheme: const AppBarTheme(
        backgroundColor: OneBitColors.topAppBar,
        foregroundColor: OneBitColors.topAppBarContent,
        elevation: 0,
        centerTitle: false,
        titleTextStyle: TextStyle(
          fontSize: 18,
          fontWeight: FontWeight.w600,
          color: OneBitColors.topAppBarContent,
        ),
      ),
      cardTheme: const CardThemeData(
        color: OneBitColors.surface,
        elevation: 0,
        margin: EdgeInsets.zero,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.cardRadius),
          ),
          side: BorderSide(color: OneBitColors.divider),
        ),
      ),
      listTileTheme: const ListTileThemeData(
        contentPadding: EdgeInsets.symmetric(horizontal: 16),
        tileColor: OneBitColors.transparent,
        selectedTileColor: OneBitColors.iconTileGreen,
      ),
      dividerTheme: const DividerThemeData(
        color: OneBitColors.divider,
        thickness: 0.5,
        space: 0,
      ),
      snackBarTheme: const SnackBarThemeData(
        backgroundColor: OneBitColors.textPrimary,
        contentTextStyle: TextStyle(fontSize: 14, color: OneBitColors.white),
        actionTextColor: OneBitColors.green,
        behavior: SnackBarBehavior.floating,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.pillRadius),
          ),
        ),
      ),
      dialogTheme: const DialogThemeData(
        backgroundColor: OneBitColors.surface,
        elevation: 0,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.cardRadius),
          ),
        ),
        titleTextStyle: TextStyle(
          fontSize: 18,
          fontWeight: FontWeight.w600,
          color: OneBitColors.textPrimary,
        ),
        contentTextStyle: TextStyle(
          fontSize: 14,
          color: OneBitColors.textSecondary,
        ),
      ),
      bottomSheetTheme: const BottomSheetThemeData(
        backgroundColor: OneBitColors.surface,
        elevation: 0,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(
            top: Radius.circular(OneBitDimens.sheetRadius),
          ),
        ),
      ),
      inputDecorationTheme: const InputDecorationTheme(
        filled: true,
        fillColor: OneBitColors.inputBackground,
        border: OutlineInputBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.pillRadius),
          ),
          borderSide: BorderSide.none,
        ),
        enabledBorder: OutlineInputBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.pillRadius),
          ),
          borderSide: BorderSide.none,
        ),
        focusedBorder: OutlineInputBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.pillRadius),
          ),
          borderSide: BorderSide(color: OneBitColors.green, width: 1),
        ),
        hintStyle: TextStyle(fontSize: 15, color: OneBitColors.timestampGrey),
        labelStyle: TextStyle(fontSize: 15, color: OneBitColors.textSecondary),
        contentPadding: EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          backgroundColor: OneBitColors.green,
          foregroundColor: OneBitColors.white,
          disabledBackgroundColor: OneBitColors.greenDisabled,
          disabledForegroundColor: OneBitColors.white,
          elevation: 0,
          minimumSize: const Size.fromHeight(OneBitDimens.buttonHeight),
          padding: const EdgeInsets.symmetric(horizontal: 24),
          shape: const StadiumBorder(),
          textStyle: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600),
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          foregroundColor: OneBitColors.textPrimary,
          disabledForegroundColor: OneBitColors.timestampGrey,
          side: const BorderSide(color: OneBitColors.inputBorder),
          padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 14),
          shape: const StadiumBorder(),
          textStyle: const TextStyle(fontSize: 15, fontWeight: FontWeight.w500),
        ),
      ),
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(
          foregroundColor: OneBitColors.greenDeep,
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          shape: const StadiumBorder(),
          textStyle: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600),
        ),
      ),
      iconButtonTheme: IconButtonThemeData(
        style: IconButton.styleFrom(
          foregroundColor: OneBitColors.textSecondary,
        ),
      ),
      // Four destinations, grey at rest and green when selected; the
      // indicator is a whisper, not a filled chip.
      navigationBarTheme: NavigationBarThemeData(
        backgroundColor: OneBitColors.bottomNavBackground,
        indicatorColor: OneBitColors.bottomNavIndicator,
        elevation: 0,
        labelTextStyle: WidgetStateProperty.resolveWith((states) {
          final selected = states.contains(WidgetState.selected);
          return TextStyle(
            fontSize: 12,
            fontWeight: selected ? FontWeight.w600 : FontWeight.w400,
            color: selected
                ? OneBitColors.bottomNavSelected
                : OneBitColors.bottomNavUnselected,
          );
        }),
        iconTheme: WidgetStateProperty.resolveWith((states) {
          final selected = states.contains(WidgetState.selected);
          return IconThemeData(
            size: 24,
            color: selected
                ? OneBitColors.bottomNavSelected
                : OneBitColors.bottomNavUnselected,
          );
        }),
      ),
      switchTheme: SwitchThemeData(
        thumbColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return OneBitColors.white;
          return OneBitColors.timestampGrey;
        }),
        trackColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return OneBitColors.green;
          return OneBitColors.inputBackground;
        }),
        trackOutlineColor: WidgetStateProperty.resolveWith((states) {
          // Track and outline collapse into one green pill when on: no
          // grey rim left behind around a filled indicator.
          return states.contains(WidgetState.selected)
              ? OneBitColors.transparent
              : OneBitColors.inputBorder;
        }),
      ),
      checkboxTheme: CheckboxThemeData(
        fillColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return OneBitColors.green;
          return OneBitColors.transparent;
        }),
        side: const BorderSide(color: OneBitColors.timestampGrey, width: 1.5),
        shape: const RoundedRectangleBorder(
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.checkboxRadius),
          ),
        ),
      ),
      radioTheme: RadioThemeData(
        fillColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return OneBitColors.green;
          return OneBitColors.timestampGrey;
        }),
      ),
      // Chips ("Unread Only" and friends) invert to green when selected,
      // which is the kit's whole selection vocabulary.
      chipTheme: const ChipThemeData(
        backgroundColor: OneBitColors.inputBackground,
        selectedColor: OneBitColors.green,
        disabledColor: OneBitColors.chatBackground,
        labelStyle: TextStyle(fontSize: 13, color: OneBitColors.textSecondary),
        secondaryLabelStyle: TextStyle(fontSize: 13, color: OneBitColors.white),
        checkmarkColor: OneBitColors.white,
        shape: StadiumBorder(side: BorderSide(color: OneBitColors.inputBorder)),
        padding: EdgeInsets.symmetric(horizontal: 12, vertical: 8),
        elevation: 0,
      ),
      progressIndicatorTheme: const ProgressIndicatorThemeData(
        color: OneBitColors.green,
        linearTrackColor: OneBitColors.inputBackground,
      ),
      floatingActionButtonTheme: const FloatingActionButtonThemeData(
        backgroundColor: OneBitColors.green,
        foregroundColor: OneBitColors.white,
        elevation: 2,
      ),
    );
  }
}

// ── Read receipts ────────────────────────────────────────────────

/// Delivery state drawn as the tick pair beside an outgoing timestamp.
enum OneBitTickStatus {
  /// Single check — the message left this device.
  sent,

  /// Double check, dimmed — delivered to the peer, read receipt pending.
  delivered,

  /// Double check, bright — the peer read it.
  read,
}

// ── OneBitAvatar ──────────────────────────────────────────────────

/// Circular avatar with a white ring and an optional online dot.
///
/// The kit draws every list-row avatar as a filled circle ringed in
/// white, which separates the face from the row background without the
/// border that would darken this light design.
class OneBitAvatar extends StatelessWidget {
  const OneBitAvatar({
    super.key,
    this.initials,
    this.name,
    this.size = OneBitDimens.avatarSize,
    this.backgroundColor = OneBitColors.iconTileGreen,
    this.textColor = OneBitColors.teal,
    this.ringColor = OneBitColors.avatarRing,
    this.showOnlineDot = false,
    this.onlineColor = OneBitColors.online,
  });

  /// Pre-computed initials; when null they are derived from [name].
  final String? initials;

  /// Full name initials are derived from — the first letter of each of
  /// the first two words. Ignored when [initials] is given.
  final String? name;

  /// Diameter of the circle, excluding the ring.
  final double size;

  /// Fill behind the initials. Defaults to the soft green tile so peer
  /// rows read as people, not as empty circles.
  final Color backgroundColor;

  /// Colour of the initials.
  final Color textColor;

  /// Ring drawn around the avatar.
  final Color ringColor;

  /// Whether to draw the green online dot on the bottom-right corner.
  final bool showOnlineDot;

  /// Colour of the online dot.
  final Color onlineColor;

  /// Matches on runs of whitespace so "Ada  Lovelace" still yields "AL".
  static final RegExp _wordBoundary = RegExp(r'\s+');

  /// Up to two initials, falling back to `'?'` for an empty name so the
  /// circle never renders blank.
  String get _label {
    final explicit = initials;
    if (explicit != null && explicit.isNotEmpty) return explicit;
    final words = (name ?? '').trim().split(_wordBoundary);
    final letters = words
        .where((word) => word.isNotEmpty)
        .take(2)
        .map((word) => word[0].toUpperCase());
    return letters.isEmpty ? '?' : letters.join();
  }

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: size,
      height: size,
      // The online dot sits on the ring's corner and must be allowed to
      // overflow the avatar's box.
      child: Stack(
        clipBehavior: Clip.none,
        children: [
          Container(
            width: size,
            height: size,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: backgroundColor,
              shape: BoxShape.circle,
              border: Border.all(
                color: ringColor,
                width: OneBitDimens.avatarRingWidth,
              ),
            ),
            child: Text(
              _label,
              style: TextStyle(
                fontSize: size * 0.4,
                fontWeight: FontWeight.w600,
                color: textColor,
              ),
            ),
          ),
          if (showOnlineDot)
            Positioned(
              right: 0,
              bottom: 0,
              child: Container(
                width: OneBitDimens.onlineDotSize,
                height: OneBitDimens.onlineDotSize,
                decoration: BoxDecoration(
                  color: onlineColor,
                  shape: BoxShape.circle,
                  border: Border.all(
                    color: OneBitColors.avatarRing,
                    width: OneBitDimens.avatarRingWidth,
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

// ── OneBitChatBubble ──────────────────────────────────────────────

/// A chat bubble: bright green with white text when outgoing, white with
/// near-black text and a grey timestamp when incoming.
///
/// The tail-side corner stays nearly square so each bubble points at the
/// side it was written from, and the timestamp plus read receipts sit on
/// one baseline inside the bubble's bottom-right.
class OneBitChatBubble extends StatelessWidget {
  const OneBitChatBubble({
    super.key,
    required this.text,
    this.timestamp,
    this.outgoing = true,
    this.status,
    this.maxWidth = OneBitDimens.bubbleMaxWidth,
  });

  /// Message body.
  final String text;

  /// Bottom-right stamp inside the bubble, e.g. `'09:41'`.
  final String? timestamp;

  /// True for the local user's messages: green fill, white text, ticks.
  final bool outgoing;

  /// Read receipt drawn next to [timestamp]; ignored when null.
  final OneBitTickStatus? status;

  /// Widest the bubble may grow before it wraps into multi-line text.
  final double maxWidth;

  @override
  Widget build(BuildContext context) {
    final backgroundColor = outgoing
        ? OneBitColors.outgoingBubble
        : OneBitColors.incomingBubble;
    final contentColor = outgoing
        ? OneBitColors.outgoingText
        : OneBitColors.incomingText;
    final stampColor = outgoing
        ? OneBitColors.timestampOnGreen
        : OneBitColors.timestampGrey;

    final radius = outgoing
        ? const BorderRadius.only(
            topLeft: Radius.circular(OneBitDimens.bubbleRadius),
            topRight: Radius.circular(OneBitDimens.bubbleRadius),
            bottomLeft: Radius.circular(OneBitDimens.bubbleRadius),
            bottomRight: Radius.circular(OneBitDimens.bubbleTailRadius),
          )
        : const BorderRadius.only(
            topLeft: Radius.circular(OneBitDimens.bubbleRadius),
            topRight: Radius.circular(OneBitDimens.bubbleRadius),
            bottomLeft: Radius.circular(OneBitDimens.bubbleTailRadius),
            bottomRight: Radius.circular(OneBitDimens.bubbleRadius),
          );

    final tickStatus = status;
    final stamp = timestamp;

    return Align(
      alignment: outgoing ? Alignment.centerRight : Alignment.centerLeft,
      child: ConstrainedBox(
        constraints: BoxConstraints(maxWidth: maxWidth),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          decoration: BoxDecoration(
            color: backgroundColor,
            borderRadius: radius,
            // Only the incoming bubble gets a shadow: it is white on a
            // tinted canvas and would otherwise merge into it.
            boxShadow: outgoing
                ? null
                : const [
                    BoxShadow(
                      color: OneBitColors.bubbleShadow,
                      blurRadius: 6,
                      offset: Offset(0, 1),
                    ),
                  ],
          ),
          child: Column(
            crossAxisAlignment: outgoing
                ? CrossAxisAlignment.end
                : CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                text,
                style: TextStyle(
                  fontSize: 15,
                  height: 1.3,
                  color: contentColor,
                ),
              ),
              if (stamp != null || tickStatus != null) ...[
                const SizedBox(height: 4),
                Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (stamp != null)
                      Text(
                        stamp,
                        style: TextStyle(fontSize: 11, color: stampColor),
                      ),
                    if (stamp != null && tickStatus != null)
                      const SizedBox(width: 4),
                    if (tickStatus != null) _Tick(status: tickStatus),
                  ],
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

// ── OneBitDateSeparator ──────────────────────────────────────────

/// Centred pill separating message groups by day ("Today", "June 3").
///
/// The kit floats the pill on the chat canvas with no leader lines; a
/// near-white fill keeps it from competing with a white incoming bubble
/// while still reading as deliberate.
class OneBitDateSeparator extends StatelessWidget {
  const OneBitDateSeparator({super.key, required this.label});

  /// Label shown inside the pill, e.g. `'Today'`.
  final String label;

  @override
  Widget build(BuildContext context) {
    return Center(
      child: DecoratedBox(
        decoration: const BoxDecoration(
          color: OneBitColors.dateSeparator,
          borderRadius: BorderRadius.all(
            Radius.circular(OneBitDimens.pillRadius),
          ),
        ),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 5),
          child: Text(
            label,
            style: const TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w500,
              color: OneBitColors.dateSeparatorText,
            ),
          ),
        ),
      ),
    );
  }
}

// ── OneBitListRow ─────────────────────────────────────────────────

/// The kit's list row: avatar or tinted icon tile, bold title, grey
/// subtitle, trailing timestamp or unread badge.
///
/// Missed call rows render the title in red — a call log only reads as
/// one when the miss is visible without opening the row.
class OneBitListRow extends StatelessWidget {
  const OneBitListRow({
    super.key,
    required this.title,
    this.subtitle,
    this.timestamp,
    this.showChevron = false,
    this.trailing,
    this.avatarInitials,
    this.name,
    this.showOnlineDot = false,
    this.isMissed = false,
    this.badgeCount = 0,
    this.leadingIcon,
    this.leadingIconColor = OneBitColors.teal,
    this.leadingIconBackground = OneBitColors.iconTileGreen,
    this.onTap,
  });

  /// Row title, rendered semibold (and in red when [isMissed]).
  final String title;

  /// Preview / secondary line, grey and single-line.
  final String? subtitle;

  /// Trailing timestamp text, grey and 12dp — the kit's chat-list stamp.
  final String? timestamp;

  /// Draws the grey chevron in the trailing slot (card / section rows).
  /// Only used when [trailing] and [timestamp] are both null.
  final bool showChevron;

  /// Fully custom trailing widget (timestamp plus badge, buttons, ...).
  /// Takes precedence over [timestamp] and [showChevron].
  final Widget? trailing;

  /// Initials for the leading [OneBitAvatar]; derived from [name] otherwise.
  final String? avatarInitials;

  /// Name the avatar initials are derived from when [avatarInitials] is null.
  final String? name;

  /// Online dot on the leading avatar.
  final bool showOnlineDot;

  /// Renders the title in the missed-call red, for call logs.
  final bool isMissed;

  /// Unread count badge drawn before the trailing slot; 0 hides it.
  final int badgeCount;

  /// Icon for the tinted-square leading slot, used when no avatar is given.
  final IconData? leadingIcon;

  /// Colour of [leadingIcon] inside its tile.
  final Color leadingIconColor;

  /// Fill of [leadingIcon]'s tile — soft green by default, grey via
  /// [OneBitColors.iconTileGrey].
  final Color leadingIconBackground;

  /// Row tap callback; null renders a non-interactive row.
  final VoidCallback? onTap;

  /// Leading slot: an [OneBitAvatar] when a name or initials are given,
  /// otherwise a soft-tinted icon tile when [leadingIcon] is set.
  Widget? get _leading {
    if (avatarInitials != null || name != null) {
      return OneBitAvatar(
        initials: avatarInitials,
        name: name,
        showOnlineDot: showOnlineDot,
      );
    }
    final icon = leadingIcon;
    if (icon != null) {
      return _IconTile(
        icon: icon,
        color: leadingIconColor,
        background: leadingIconBackground,
      );
    }
    return null;
  }

  @override
  Widget build(BuildContext context) {
    final leading = _leading;
    final subtitleText = subtitle;
    final trailingWidget = trailing;
    final trailingText = timestamp;
    final titleColor = isMissed
        ? OneBitColors.missedRed
        : OneBitColors.nameDark;

    // The trailing slot has a documented precedence: a caller's widget,
    // then a plain grey timestamp (chat / call logs), then the chevron
    // (card / section rows). Exactly one of them is ever built.
    Widget? trailingSlot;
    if (trailingWidget != null) {
      trailingSlot = trailingWidget;
    } else if (trailingText != null) {
      trailingSlot = Text(
        trailingText,
        style: const TextStyle(fontSize: 12, color: OneBitColors.timestampGrey),
      );
    } else if (showChevron) {
      trailingSlot = const Icon(
        Icons.chevron_right,
        size: 20,
        color: OneBitColors.timestampGrey,
      );
    }

    return InkWell(
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
        child: Row(
          children: [
            // Null-aware element: a row with no leading icon must not grow a gap.
            ?leading,
            if (leading != null) const SizedBox(width: 14),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 16,
                      fontWeight: FontWeight.w600,
                      color: titleColor,
                    ),
                  ),
                  if (subtitleText != null) ...[
                    const SizedBox(height: 3),
                    Text(
                      subtitleText,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 14,
                        color: OneBitColors.textSecondary,
                      ),
                    ),
                  ],
                ],
              ),
            ),
            if (badgeCount > 0) ...[
              const SizedBox(width: 8),
              _UnreadBadge(count: badgeCount),
            ],
            if (trailingSlot != null) ...[
              const SizedBox(width: 8),
              trailingSlot,
            ],
          ],
        ),
      ),
    );
  }
}

// ── OneBitGreenButton ────────────────────────────────────────────

/// Pill primary action (Done / Send / Accept): green fill, white label,
/// ~50dp high, fully rounded.
class OneBitGreenButton extends StatelessWidget {
  const OneBitGreenButton({
    super.key,
    required this.label,
    required this.onPressed,
    this.icon,
    this.height = OneBitDimens.buttonHeight,
    this.expanded = true,
    this.loading = false,
  });

  /// Button label.
  final String label;

  /// Tap callback; pass null (or set [loading]) to render it disabled.
  final VoidCallback? onPressed;

  /// Optional leading icon, e.g. `Icons.check`.
  final IconData? icon;

  /// Fixed height of the pill — the kit's buttons are all one height.
  final double height;

  /// Grows the button to the full available width, the kit's default.
  final bool expanded;

  /// Renders a spinner and disables the button; parent state owns the
  /// actual async work.
  final bool loading;

  @override
  Widget build(BuildContext context) {
    final leading = icon;

    final labelWidget = Text(
      label,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600),
    );

    final child = loading
        ? const SizedBox(
            width: 20,
            height: 20,
            child: CircularProgressIndicator(
              strokeWidth: 2,
              color: OneBitColors.white,
            ),
          )
        : leading == null
        ? labelWidget
        : Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(leading, size: 20, color: OneBitColors.white),
              const SizedBox(width: 8),
              labelWidget,
            ],
          );

    final button = FilledButton(
      onPressed: loading ? null : onPressed,
      style: FilledButton.styleFrom(
        backgroundColor: OneBitColors.green,
        foregroundColor: OneBitColors.white,
        disabledBackgroundColor: OneBitColors.greenDisabled,
        disabledForegroundColor: OneBitColors.white,
        elevation: 0,
        minimumSize: Size(0, height),
        padding: const EdgeInsets.symmetric(horizontal: 24),
        shape: const StadiumBorder(),
        textStyle: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600),
      ),
      child: child,
    );

    return expanded ? SizedBox(width: double.infinity, child: button) : button;
  }
}

// ── OneBitPillInput ──────────────────────────────────────────────

/// Rounded search / message input: grey pill, leading grey icon, trailing
/// green circular action button (mic, send).
///
/// The trailing button is only drawn when both [actionIcon] and
/// [onActionPressed] are supplied, so a plain search field can drop it
/// without reaching for a flag.
class OneBitPillInput extends StatelessWidget {
  const OneBitPillInput({
    super.key,
    required this.controller,
    this.hintText,
    this.leadingIcon = Icons.search,
    this.leadingIconColor = OneBitColors.timestampGrey,
    this.actionIcon = Icons.mic,
    this.onActionPressed,
    this.onSubmitted,
    this.keyboardType,
    this.textInputAction = TextInputAction.send,
    this.height = OneBitDimens.inputHeight,
    this.fillColor = OneBitColors.inputBackground,
    this.borderColor = OneBitColors.inputBorder,
  });

  /// Controller for the inner [TextField].
  final TextEditingController controller;

  /// Placeholder text, grey.
  final String? hintText;

  /// Leading icon, grey by default.
  final IconData leadingIcon;

  /// Colour of [leadingIcon].
  final Color leadingIconColor;

  /// Trailing action icon, white on a green circle; null hides it.
  final IconData? actionIcon;

  /// Callback for the trailing action button.
  final VoidCallback? onActionPressed;

  /// Callback for the keyboard's action key.
  final ValueChanged<String>? onSubmitted;

  /// Keyboard type forwarded to the inner [TextField].
  final TextInputType? keyboardType;

  /// Keyboard action forwarded to the inner [TextField].
  final TextInputAction textInputAction;

  /// Pill height.
  final double height;

  /// Pill fill.
  final Color fillColor;

  /// Pill border colour.
  final Color borderColor;

  @override
  Widget build(BuildContext context) {
    final action = actionIcon;

    return Container(
      height: height,
      padding: const EdgeInsets.only(left: 6, right: 6),
      decoration: BoxDecoration(
        color: fillColor,
        borderRadius: BorderRadius.circular(OneBitDimens.pillRadius),
        border: Border.all(color: borderColor),
      ),
      child: Row(
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 10),
            child: Icon(leadingIcon, size: 20, color: leadingIconColor),
          ),
          Expanded(
            child: TextField(
              controller: controller,
              keyboardType: keyboardType,
              textInputAction: textInputAction,
              onSubmitted: onSubmitted,
              style: const TextStyle(
                fontSize: 15,
                color: OneBitColors.textPrimary,
              ),
              cursorColor: OneBitColors.green,
              decoration: InputDecoration(
                hintText: hintText,
                hintStyle: const TextStyle(
                  fontSize: 15,
                  color: OneBitColors.timestampGrey,
                ),
                border: InputBorder.none,
                isDense: true,
                contentPadding: EdgeInsets.zero,
              ),
            ),
          ),
          if (action != null && onActionPressed != null)
            Padding(
              padding: const EdgeInsets.all(4),
              // Material + InkWell rather than a bare IconButton: the
              // green disc is drawn by the Material's circular shape, so
              // the ripple stays inside the circle.
              child: Material(
                color: OneBitColors.green,
                shape: const CircleBorder(),
                child: InkWell(
                  onTap: onActionPressed,
                  customBorder: const CircleBorder(),
                  child: SizedBox(
                    width: OneBitDimens.inputActionSize,
                    height: OneBitDimens.inputActionSize,
                    child: Icon(
                      action,
                      size: OneBitDimens.inputActionIconSize,
                      color: OneBitColors.white,
                    ),
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

// ── OneBitCallBackground ─────────────────────────────────────────

/// Full-bleed blurred backdrop for the call screens.
///
/// The kit puts a photo (or gradient) behind the call UI and blurs it
/// into a flat wash so white text stays legible. [ImageFiltered] does
/// the blur on the compositor thread — no blur package, no per-frame
/// cost in the widget layer — and a scrim over the top keeps the name
/// and subtitle readable when the source image is bright.
class OneBitCallBackground extends StatelessWidget {
  const OneBitCallBackground({
    super.key,
    required this.child,
    this.backdrop,
    this.sigma = OneBitDimens.callBlurSigma,
  });

  /// The screen content (avatar, name, controls) drawn over the blur.
  final Widget child;

  /// Photo or gradient painted behind [child]; defaults to a flat
  /// teal-green wash.
  final Widget? backdrop;

  /// Blur radius in logical pixels; the reference uses a heavy blur.
  final double sigma;

  @override
  Widget build(BuildContext context) {
    return Stack(
      children: [
        Positioned.fill(
          child: ImageFiltered(
            imageFilter: ImageFilter.blur(sigmaX: sigma, sigmaY: sigma),
            child:
                backdrop ??
                const DecoratedBox(
                  decoration: BoxDecoration(color: OneBitColors.teal),
                ),
          ),
        ),
        const Positioned.fill(
          child: DecoratedBox(
            decoration: BoxDecoration(color: OneBitColors.callScrim),
          ),
        ),
        child,
      ],
    );
  }
}

// ── Private pieces ───────────────────────────────────────────────

/// The single/double check beside an outgoing timestamp.
///
/// Private on purpose: receipt colour is a palette decision, and the
/// enum is the whole knob a caller needs.
class _Tick extends StatelessWidget {
  const _Tick({required this.status});

  final OneBitTickStatus status;

  @override
  Widget build(BuildContext context) {
    return Icon(
      status == OneBitTickStatus.sent ? Icons.check : Icons.done_all,
      size: 14,
      // Only "read" burns bright; sent and delivered share the dim shade
      // so an unread message does not advertise itself.
      color: status == OneBitTickStatus.read
          ? OneBitColors.tickRead
          : OneBitColors.tickSent,
    );
  }
}

/// Soft-tinted rounded square carrying an icon — the kit's card / section
/// row leading.
class _IconTile extends StatelessWidget {
  const _IconTile({
    required this.icon,
    required this.color,
    required this.background,
  });

  final IconData icon;
  final Color color;
  final Color background;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: OneBitDimens.iconTileSize,
      height: OneBitDimens.iconTileSize,
      decoration: BoxDecoration(
        color: background,
        borderRadius: BorderRadius.circular(OneBitDimens.iconTileRadius),
      ),
      child: Icon(icon, size: OneBitDimens.iconTileIconSize, color: color),
    );
  }
}

/// Green unread count pill; caps at "99+" so a busy chat never stretches
/// the row.
class _UnreadBadge extends StatelessWidget {
  const _UnreadBadge({required this.count});

  final int count;

  @override
  Widget build(BuildContext context) {
    final label = count > 99 ? '99+' : '$count';

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
      decoration: const BoxDecoration(
        color: OneBitColors.green,
        borderRadius: BorderRadius.all(
          Radius.circular(OneBitDimens.badgeRadius),
        ),
      ),
      child: Text(
        label,
        style: const TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: OneBitColors.white,
        ),
      ),
    );
  }
}
