/// Helpers for comparing URL origins (`scheme + host + effectivePort`) consistently
/// when enforcing credential boundaries across provider and MCP edits.
abstract final class UrlOrigin {
  /// Returns a normalized `scheme://host:effectivePort` string, or `null` when
  /// [rawUrl] is not a valid absolute URL with an explicit scheme and host.
  static String? normalize(String rawUrl) {
    final trimmed = rawUrl.trim();
    if (trimmed.isEmpty) return null;
    final uri = Uri.tryParse(trimmed);
    if (uri == null || !uri.hasScheme || uri.host.isEmpty) return null;
    final scheme = uri.scheme.toLowerCase();
    final host = uri.host.toLowerCase();
    final port = effectivePort(uri, scheme);
    if (port == null) return null;
    final formattedHost = host.contains(':') ? '[$host]' : host;
    return '$scheme://$formattedHost:$port';
  }

  /// Resolves the effective port for [uri], using standard defaults for http/https.
  static int? effectivePort(Uri uri, [String? normalizedScheme]) {
    if (uri.hasPort) {
      return uri.port > 0 ? uri.port : null;
    }
    final scheme = normalizedScheme ?? uri.scheme.toLowerCase();
    return switch (scheme) {
      'http' || 'ws' => 80,
      'https' || 'wss' => 443,
      _ => null,
    };
  }

  /// Returns `true` only when both URLs parse to the exact same normalized origin.
  static bool sameOrigin(String firstUrl, String secondUrl) {
    final first = normalize(firstUrl);
    final second = normalize(secondUrl);
    return first != null && second != null && first == second;
  }
}
