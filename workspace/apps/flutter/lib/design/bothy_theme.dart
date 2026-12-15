import 'package:material_ui/material_ui.dart';

/// Stitch "Bothy 手机端" v2 color tokens matching `PhoneTheme.kt`.
@immutable
class BothyColors extends ThemeExtension<BothyColors> {
  const BothyColors({
    required this.bg,
    required this.panel,
    required this.elevated,
    required this.border,
    required this.borderSubtle,
    required this.text,
    required this.muted,
    required this.tertiary,
    required this.accent,
    required this.accentSoft,
    required this.ink,
    required this.inkSoft,
    required this.activity,
    required this.activitySoft,
    required this.danger,
    required this.success,
    required this.warning,
    required this.userBubble,
    required this.codeBg,
    required this.isDark,
  });

  final Color bg;
  final Color panel;
  final Color elevated;
  final Color border;
  final Color borderSubtle;
  final Color text;
  final Color muted;
  final Color tertiary;
  final Color accent;
  final Color accentSoft;
  final Color ink;
  final Color inkSoft;
  final Color activity;
  final Color activitySoft;
  final Color danger;
  final Color success;
  final Color warning;
  final Color userBubble;
  final Color codeBg;
  final bool isDark;

  static const BothyColors light = BothyColors(
    bg: Color(0xFFFBF9F4),
    panel: Color(0xFFF5F4EE),
    elevated: Color(0xFFFFFFFF),
    border: Color(0xFFE2DFD8),
    borderSubtle: Color(0xFFE9E8E3),
    text: Color(0xFF1B1C19),
    muted: Color(0xFF56615B),
    tertiary: Color(0xFF6F7973),
    accent: Color(0xFF005238),
    accentSoft: Color(0xFFDAE5DD),
    ink: Color(0xFF1B1C19),
    inkSoft: Color(0xFF3F4943),
    activity: Color(0xFF904E00),
    activitySoft: Color(0xFFFFDCC2),
    danger: Color(0xFFBA1A1A),
    success: Color(0xFF1F6B4E),
    warning: Color(0xFF904E00),
    userBubble: Color(0xFFD6E5D8),
    codeBg: Color(0xFFEFEEE9),
    isDark: false,
  );

  static const BothyColors dark = BothyColors(
    bg: Color(0xFF1B1A17),
    panel: Color(0xFF21201D),
    elevated: Color(0xFF2A2925),
    border: Color(0xFF3A3934),
    borderSubtle: Color(0xFF31302B),
    text: Color(0xFFEDEAE2),
    muted: Color(0xFFA3A49C),
    tertiary: Color(0xFF85867E),
    accent: Color(0xFF78D5A3),
    accentSoft: Color(0xFF1F362B),
    ink: Color(0xFFEDEAE2),
    inkSoft: Color(0xFFC9C6BE),
    activity: Color(0xFFFFB77A),
    activitySoft: Color(0xFF3A2A1C),
    danger: Color(0xFFFFB4AB),
    success: Color(0xFF78D5A3),
    warning: Color(0xFFFFB77A),
    userBubble: Color(0xFF24493A),
    codeBg: Color(0xFF161512),
    isDark: true,
  );

  static BothyColors of(BuildContext context) {
    final ext = Theme.of(context).extension<BothyColors>();
    if (ext != null) return ext;
    return Theme.of(context).brightness == Brightness.dark ? dark : light;
  }

  @override
  BothyColors copyWith({
    Color? bg,
    Color? panel,
    Color? elevated,
    Color? border,
    Color? borderSubtle,
    Color? text,
    Color? muted,
    Color? tertiary,
    Color? accent,
    Color? accentSoft,
    Color? ink,
    Color? inkSoft,
    Color? activity,
    Color? activitySoft,
    Color? danger,
    Color? success,
    Color? warning,
    Color? userBubble,
    Color? codeBg,
    bool? isDark,
  }) =>
      BothyColors(
        bg: bg ?? this.bg,
        panel: panel ?? this.panel,
        elevated: elevated ?? this.elevated,
        border: border ?? this.border,
        borderSubtle: borderSubtle ?? this.borderSubtle,
        text: text ?? this.text,
        muted: muted ?? this.muted,
        tertiary: tertiary ?? this.tertiary,
        accent: accent ?? this.accent,
        accentSoft: accentSoft ?? this.accentSoft,
        ink: ink ?? this.ink,
        inkSoft: inkSoft ?? this.inkSoft,
        activity: activity ?? this.activity,
        activitySoft: activitySoft ?? this.activitySoft,
        danger: danger ?? this.danger,
        success: success ?? this.success,
        warning: warning ?? this.warning,
        userBubble: userBubble ?? this.userBubble,
        codeBg: codeBg ?? this.codeBg,
        isDark: isDark ?? this.isDark,
      );

  @override
  BothyColors lerp(ThemeExtension<BothyColors>? other, double t) {
    if (other is! BothyColors) return this;
    return BothyColors(
      bg: Color.lerp(bg, other.bg, t)!,
      panel: Color.lerp(panel, other.panel, t)!,
      elevated: Color.lerp(elevated, other.elevated, t)!,
      border: Color.lerp(border, other.border, t)!,
      borderSubtle: Color.lerp(borderSubtle, other.borderSubtle, t)!,
      text: Color.lerp(text, other.text, t)!,
      muted: Color.lerp(muted, other.muted, t)!,
      tertiary: Color.lerp(tertiary, other.tertiary, t)!,
      accent: Color.lerp(accent, other.accent, t)!,
      accentSoft: Color.lerp(accentSoft, other.accentSoft, t)!,
      ink: Color.lerp(ink, other.ink, t)!,
      inkSoft: Color.lerp(inkSoft, other.inkSoft, t)!,
      activity: Color.lerp(activity, other.activity, t)!,
      activitySoft: Color.lerp(activitySoft, other.activitySoft, t)!,
      danger: Color.lerp(danger, other.danger, t)!,
      success: Color.lerp(success, other.success, t)!,
      warning: Color.lerp(warning, other.warning, t)!,
      userBubble: Color.lerp(userBubble, other.userBubble, t)!,
      codeBg: Color.lerp(codeBg, other.codeBg, t)!,
      isDark: t < 0.5 ? isDark : other.isDark,
    );
  }
}

/// Horizontal margin matching `PHONE_MARGIN = 20.dp` in `PhoneTheme.kt`.
const double kPhoneMargin = 20.0;

/// Builds the Stitch Material 3 theme for [brightness].
ThemeData buildBothyTheme(Brightness brightness) {
  final colors =
      brightness == Brightness.dark ? BothyColors.dark : BothyColors.light;
  final onAccent = colors.isDark ? const Color(0xFF062115) : Colors.white;
  final onDanger = colors.isDark ? const Color(0xFF410002) : Colors.white;

  final scheme = ColorScheme(
    brightness: brightness,
    primary: colors.accent,
    onPrimary: onAccent,
    primaryContainer: colors.accentSoft,
    onPrimaryContainer: colors.text,
    secondary: colors.activity,
    onSecondary: colors.isDark ? const Color(0xFF2D1600) : Colors.white,
    secondaryContainer: colors.activitySoft,
    onSecondaryContainer: colors.text,
    tertiary: colors.success,
    onTertiary: onAccent,
    error: colors.danger,
    onError: onDanger,
    surface: colors.bg,
    onSurface: colors.text,
    surfaceContainerLowest: colors.elevated,
    surfaceContainerLow: colors.panel,
    surfaceContainer: colors.panel,
    surfaceContainerHigh: colors.elevated,
    surfaceContainerHighest: colors.codeBg,
    onSurfaceVariant: colors.muted,
    outline: colors.border,
    outlineVariant: colors.borderSubtle,
  );

  final textTheme = TextTheme(
    headlineMedium: TextStyle(
      fontSize: 26,
      height: 34 / 26,
      fontWeight: FontWeight.w600,
      color: colors.text,
    ),
    titleLarge: TextStyle(
      fontSize: 20,
      height: 28 / 20,
      fontWeight: FontWeight.w600,
      color: colors.text,
    ),
    titleMedium: TextStyle(
      fontSize: 18,
      height: 24 / 18,
      fontWeight: FontWeight.w600,
      color: colors.text,
    ),
    bodyLarge: TextStyle(
      fontSize: 16,
      height: 24 / 16,
      color: colors.text,
    ),
    bodyMedium: TextStyle(
      fontSize: 14,
      height: 20 / 14,
      color: colors.text,
    ),
    bodySmall: TextStyle(
      fontSize: 12,
      height: 16 / 12,
      color: colors.muted,
    ),
    labelLarge: TextStyle(
      fontSize: 13,
      height: 18 / 13,
      fontWeight: FontWeight.w500,
      color: colors.text,
    ),
    labelMedium: TextStyle(
      fontSize: 13,
      height: 18 / 13,
      fontWeight: FontWeight.w500,
      color: colors.muted,
    ),
    labelSmall: TextStyle(
      fontSize: 11,
      height: 14 / 11,
      fontWeight: FontWeight.w500,
      letterSpacing: 0.4,
      color: colors.muted,
    ),
  );

  return ThemeData(
    useMaterial3: true,
    brightness: brightness,
    colorScheme: scheme,
    scaffoldBackgroundColor: colors.bg,
    textTheme: textTheme,
    extensions: <ThemeExtension<dynamic>>[colors],
    appBarTheme: AppBarTheme(
      backgroundColor: colors.bg,
      foregroundColor: colors.text,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0,
      titleTextStyle: textTheme.titleLarge,
    ),
    cardTheme: CardThemeData(
      color: colors.elevated,
      elevation: 0,
      margin: EdgeInsets.zero,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: colors.border),
      ),
    ),
    dividerTheme: DividerThemeData(
      color: colors.borderSubtle,
      thickness: 1,
      space: 1,
    ),
    drawerTheme: DrawerThemeData(
      backgroundColor: colors.panel,
      surfaceTintColor: Colors.transparent,
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: colors.elevated,
      surfaceTintColor: Colors.transparent,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(24)),
      ),
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: colors.elevated,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(20),
        side: BorderSide(color: colors.border),
      ),
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: colors.panel,
      contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: colors.border),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: colors.border),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: colors.accent, width: 1.5),
      ),
    ),
    snackBarTheme: SnackBarThemeData(
      backgroundColor: colors.ink,
      contentTextStyle: TextStyle(color: colors.bg, fontSize: 14),
      behavior: SnackBarBehavior.floating,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
    ),
  );
}
