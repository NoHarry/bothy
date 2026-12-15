import 'dart:convert';

/// Lossless JSON AST preserving exact numeric lexemes and exact arbitrary-precision
/// decimal equality without rounding through IEEE-754 `double`.
sealed class LosslessJsonValue {
  const LosslessJsonValue();

  /// Formats this value as pretty-printed JSON preserving exact original numeric tokens.
  String toPrettyJson({String indent = '  '}) {
    final out = StringBuffer();
    _writePretty(out, indent, 0);
    return out.toString();
  }

  void _writePretty(StringBuffer out, String indent, int depth);
}

final class LosslessJsonNull extends LosslessJsonValue {
  const LosslessJsonNull();

  @override
  void _writePretty(StringBuffer out, String indent, int depth) =>
      out.write('null');

  @override
  bool operator ==(Object other) => other is LosslessJsonNull;

  @override
  int get hashCode => 0;
}

final class LosslessJsonBool extends LosslessJsonValue {
  const LosslessJsonBool(this.value);

  final bool value;

  @override
  void _writePretty(StringBuffer out, String indent, int depth) =>
      out.write(value ? 'true' : 'false');

  @override
  bool operator ==(Object other) =>
      other is LosslessJsonBool && other.value == value;

  @override
  int get hashCode => value.hashCode;
}

final class LosslessJsonString extends LosslessJsonValue {
  const LosslessJsonString(this.value);

  final String value;

  @override
  void _writePretty(StringBuffer out, String indent, int depth) =>
      out.write(jsonEncode(value));

  @override
  bool operator ==(Object other) =>
      other is LosslessJsonString && other.value == value;

  @override
  int get hashCode => value.hashCode;
}

/// Exact canonical representation of a JSON decimal number:
/// `(-1)^negative * significand * 10^exponent10`, normalized so zero is always
/// `(false, 0, 0)` and non-zero `significand` has no trailing base-10 zeros.
final class LosslessJsonNumber extends LosslessJsonValue {
  const LosslessJsonNumber({
    required this.raw,
    required this.negative,
    required this.significand,
    required this.exponent10,
  });

  final String raw;
  final bool negative;
  final BigInt significand;
  final BigInt exponent10;

  factory LosslessJsonNumber.fromRaw(String raw) {
    var idx = 0;
    var negative = false;
    if (idx < raw.length && raw.codeUnitAt(idx) == 0x2D /* - */) {
      negative = true;
      idx++;
    }
    final intStart = idx;
    while (idx < raw.length && _isDigit(raw.codeUnitAt(idx))) {
      idx++;
    }
    final intPart = raw.substring(intStart, idx);

    var fracPart = '';
    if (idx < raw.length && raw.codeUnitAt(idx) == 0x2E /* . */) {
      idx++;
      final fracStart = idx;
      while (idx < raw.length && _isDigit(raw.codeUnitAt(idx))) {
        idx++;
      }
      fracPart = raw.substring(fracStart, idx);
    }

    var expVal = BigInt.zero;
    if (idx < raw.length &&
        (raw.codeUnitAt(idx) == 0x65 /* e */ ||
            raw.codeUnitAt(idx) == 0x45 /* E */)) {
      idx++;
      expVal = BigInt.parse(raw.substring(idx));
    }

    final combined = '$intPart$fracPart';
    var firstNonZero = 0;
    while (firstNonZero < combined.length &&
        combined.codeUnitAt(firstNonZero) == 0x30 /* 0 */) {
      firstNonZero++;
    }
    if (firstNonZero == combined.length) {
      return LosslessJsonNumber(
        raw: raw,
        negative: false,
        significand: BigInt.zero,
        exponent10: BigInt.zero,
      );
    }
    var lastNonZero = combined.length - 1;
    while (lastNonZero > firstNonZero &&
        combined.codeUnitAt(lastNonZero) == 0x30 /* 0 */) {
      lastNonZero--;
    }
    final trailingZeros = (combined.length - 1) - lastNonZero;
    final significantDigits = combined.substring(firstNonZero, lastNonZero + 1);
    final significand = BigInt.parse(significantDigits);
    final exponent10 =
        expVal - BigInt.from(fracPart.length) + BigInt.from(trailingZeros);
    return LosslessJsonNumber(
      raw: raw,
      negative: negative,
      significand: significand,
      exponent10: exponent10,
    );
  }

  @override
  void _writePretty(StringBuffer out, String indent, int depth) =>
      out.write(raw);

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is LosslessJsonNumber &&
          other.negative == negative &&
          other.significand == significand &&
          other.exponent10 == exponent10;

  @override
  int get hashCode => Object.hash(negative, significand, exponent10);
}

final class LosslessJsonArray extends LosslessJsonValue {
  const LosslessJsonArray(this.items);

  final List<LosslessJsonValue> items;

  @override
  void _writePretty(StringBuffer out, String indent, int depth) {
    if (items.isEmpty) {
      out.write('[]');
      return;
    }
    final childIndent = indent * (depth + 1);
    final closingIndent = indent * depth;
    out.writeln('[');
    for (var i = 0; i < items.length; i++) {
      out.write(childIndent);
      items[i]._writePretty(out, indent, depth + 1);
      if (i + 1 < items.length) {
        out.writeln(',');
      } else {
        out.writeln();
      }
    }
    out.write(closingIndent);
    out.write(']');
  }

  @override
  bool operator ==(Object other) {
    if (identical(this, other)) return true;
    if (other is! LosslessJsonArray || other.items.length != items.length) {
      return false;
    }
    for (var i = 0; i < items.length; i++) {
      if (items[i] != other.items[i]) return false;
    }
    return true;
  }

  @override
  int get hashCode => Object.hashAll(items);
}

final class LosslessJsonObject extends LosslessJsonValue {
  LosslessJsonObject(this.entries)
      : _map = <String, LosslessJsonValue>{
          for (final entry in entries) entry.key: entry.value,
        };

  final List<MapEntry<String, LosslessJsonValue>> entries;
  final Map<String, LosslessJsonValue> _map;

  bool get hasDuplicateKeys => _map.length != entries.length;

  @override
  void _writePretty(StringBuffer out, String indent, int depth) {
    if (entries.isEmpty) {
      out.write('{}');
      return;
    }
    final childIndent = indent * (depth + 1);
    final closingIndent = indent * depth;
    out.writeln('{');
    for (var i = 0; i < entries.length; i++) {
      final entry = entries[i];
      out.write(childIndent);
      out.write(jsonEncode(entry.key));
      out.write(': ');
      entry.value._writePretty(out, indent, depth + 1);
      if (i + 1 < entries.length) {
        out.writeln(',');
      } else {
        out.writeln();
      }
    }
    out.write(closingIndent);
    out.write('}');
  }

  @override
  bool operator ==(Object other) {
    if (identical(this, other)) return true;
    if (other is! LosslessJsonObject) return false;
    if (hasDuplicateKeys || other.hasDuplicateKeys) {
      if (entries.length != other.entries.length) return false;
      for (var i = 0; i < entries.length; i++) {
        if (entries[i].key != other.entries[i].key ||
            entries[i].value != other.entries[i].value) {
          return false;
        }
      }
      return true;
    }
    if (_map.length != other._map.length) return false;
    for (final entry in _map.entries) {
      if (!other._map.containsKey(entry.key)) return false;
      if (other._map[entry.key] != entry.value) return false;
    }
    return true;
  }

  @override
  int get hashCode => hasDuplicateKeys
      ? Object.hashAll(entries.map((e) => Object.hash(e.key, e.value)))
      : Object.hashAllUnordered(
          _map.entries.map((e) => Object.hash(e.key, e.value)),
        );
}

/// Parses strict RFC 8259 JSON without lossy IEEE-754 number conversion,
/// returning `null` if [source] is not valid JSON or exceeds nesting limits.
LosslessJsonValue? tryParseLosslessJson(String source) {
  try {
    return _LosslessJsonParser(source).parseDocument();
  } catch (_) {
    return null;
  }
}

/// Pretty-prints [raw] JSON while preserving exact numeric tokens without
/// rounding through `double`. Falls back to [raw] on any parse or format error.
String formatLosslessJson(String raw, {String indent = '  '}) {
  try {
    final parsed = _LosslessJsonParser(raw).parseDocument();
    return parsed.toPrettyJson(indent: indent);
  } catch (_) {
    return raw;
  }
}

bool _isDigit(int code) => code >= 0x30 && code <= 0x39;

int _hexDigit(int code) {
  if (code >= 0x30 && code <= 0x39) return code - 0x30;
  if (code >= 0x41 && code <= 0x46) return code - 0x41 + 10;
  if (code >= 0x61 && code <= 0x66) return code - 0x61 + 10;
  return -1;
}

class _LosslessJsonParser {
  _LosslessJsonParser(this.source);

  static const int _maxDepth = 256;

  final String source;
  int _pos = 0;
  int _depth = 0;

  LosslessJsonValue parseDocument() {
    _skipWhitespace();
    final value = _parseValue();
    _skipWhitespace();
    if (_pos != source.length) {
      throw FormatException('Unexpected trailing content', source, _pos);
    }
    return value;
  }

  LosslessJsonValue _parseValue() {
    if (_pos >= source.length) {
      throw FormatException('Unexpected end of JSON', source, _pos);
    }
    final code = source.codeUnitAt(_pos);
    return switch (code) {
      0x7B /* { */ => _parseObject(),
      0x5B /* [ */ => _parseArray(),
      0x22 /* " */ => LosslessJsonString(_parseString()),
      0x74 /* t */ => _parseLiteral('true', const LosslessJsonBool(true)),
      0x66 /* f */ => _parseLiteral('false', const LosslessJsonBool(false)),
      0x6E /* n */ => _parseLiteral('null', const LosslessJsonNull()),
      0x2D /* - */ || >= 0x30 && <= 0x39 => _parseNumber(),
      _ => throw FormatException('Unexpected token', source, _pos),
    };
  }

  LosslessJsonValue _parseLiteral(String expected, LosslessJsonValue value) {
    if (!source.startsWith(expected, _pos)) {
      throw FormatException('Invalid literal', source, _pos);
    }
    _pos += expected.length;
    return value;
  }

  LosslessJsonObject _parseObject() {
    _enterContainer();
    try {
      _pos++; // '{'
      _skipWhitespace();
      final entries = <MapEntry<String, LosslessJsonValue>>[];
      if (_pos < source.length && source.codeUnitAt(_pos) == 0x7D /* } */) {
        _pos++;
        return LosslessJsonObject(entries);
      }
      while (true) {
        _skipWhitespace();
        if (_pos >= source.length || source.codeUnitAt(_pos) != 0x22 /* " */) {
          throw FormatException('Expected object key', source, _pos);
        }
        final key = _parseString();
        _skipWhitespace();
        if (_pos >= source.length || source.codeUnitAt(_pos) != 0x3A /* : */) {
          throw FormatException('Expected ":" after key', source, _pos);
        }
        _pos++;
        _skipWhitespace();
        final value = _parseValue();
        entries.add(MapEntry<String, LosslessJsonValue>(key, value));
        _skipWhitespace();
        if (_pos >= source.length) {
          throw FormatException('Unterminated object', source, _pos);
        }
        final next = source.codeUnitAt(_pos);
        if (next == 0x7D /* } */) {
          _pos++;
          return LosslessJsonObject(entries);
        }
        if (next != 0x2C /* , */) {
          throw FormatException('Expected "," or "}"', source, _pos);
        }
        _pos++;
      }
    } finally {
      _depth--;
    }
  }

  LosslessJsonArray _parseArray() {
    _enterContainer();
    try {
      _pos++; // '['
      _skipWhitespace();
      final items = <LosslessJsonValue>[];
      if (_pos < source.length && source.codeUnitAt(_pos) == 0x5D /* ] */) {
        _pos++;
        return LosslessJsonArray(items);
      }
      while (true) {
        _skipWhitespace();
        items.add(_parseValue());
        _skipWhitespace();
        if (_pos >= source.length) {
          throw FormatException('Unterminated array', source, _pos);
        }
        final next = source.codeUnitAt(_pos);
        if (next == 0x5D /* ] */) {
          _pos++;
          return LosslessJsonArray(items);
        }
        if (next != 0x2C /* , */) {
          throw FormatException('Expected "," or "]"', source, _pos);
        }
        _pos++;
      }
    } finally {
      _depth--;
    }
  }

  String _parseString() {
    _pos++; // '"'
    final out = StringBuffer();
    while (_pos < source.length) {
      final code = source.codeUnitAt(_pos++);
      if (code == 0x22 /* " */) {
        return out.toString();
      }
      if (code < 0x20) {
        throw FormatException('Unescaped control character', source, _pos - 1);
      }
      if (code != 0x5C /* \ */) {
        out.writeCharCode(code);
        continue;
      }
      if (_pos >= source.length) {
        throw FormatException('Unterminated escape sequence', source, _pos);
      }
      final esc = source.codeUnitAt(_pos++);
      switch (esc) {
        case 0x22: // "
        case 0x5C: // \
        case 0x2F: // /
          out.writeCharCode(esc);
        case 0x62: // b
          out.writeCharCode(0x08);
        case 0x66: // f
          out.writeCharCode(0x0C);
        case 0x6E: // n
          out.writeCharCode(0x0A);
        case 0x72: // r
          out.writeCharCode(0x0D);
        case 0x74: // t
          out.writeCharCode(0x09);
        case 0x75: // uXXXX
          if (_pos + 4 > source.length) {
            throw FormatException('Invalid unicode escape', source, _pos);
          }
          var codeUnit = 0;
          for (var i = 0; i < 4; i++) {
            final digit = _hexDigit(source.codeUnitAt(_pos + i));
            if (digit < 0) {
              throw FormatException('Invalid unicode escape', source, _pos + i);
            }
            codeUnit = (codeUnit << 4) | digit;
          }
          _pos += 4;
          out.writeCharCode(codeUnit);
        default:
          throw FormatException('Invalid escape character', source, _pos - 1);
      }
    }
    throw FormatException('Unterminated string', source, _pos);
  }

  LosslessJsonNumber _parseNumber() {
    final start = _pos;
    if (_pos < source.length && source.codeUnitAt(_pos) == 0x2D /* - */) {
      _pos++;
    }
    if (_pos >= source.length) {
      throw FormatException('Expected digit', source, _pos);
    }
    if (source.codeUnitAt(_pos) == 0x30 /* 0 */) {
      _pos++;
      if (_pos < source.length && _isDigit(source.codeUnitAt(_pos))) {
        throw FormatException('Leading zeros are not allowed', source, _pos);
      }
    } else if (_isDigit(source.codeUnitAt(_pos))) {
      while (_pos < source.length && _isDigit(source.codeUnitAt(_pos))) {
        _pos++;
      }
    } else {
      throw FormatException('Expected digit', source, _pos);
    }

    if (_pos < source.length && source.codeUnitAt(_pos) == 0x2E /* . */) {
      _pos++;
      if (_pos >= source.length || !_isDigit(source.codeUnitAt(_pos))) {
        throw FormatException('Expected fraction digit', source, _pos);
      }
      while (_pos < source.length && _isDigit(source.codeUnitAt(_pos))) {
        _pos++;
      }
    }

    if (_pos < source.length &&
        (source.codeUnitAt(_pos) == 0x65 /* e */ ||
            source.codeUnitAt(_pos) == 0x45 /* E */)) {
      _pos++;
      if (_pos < source.length &&
          (source.codeUnitAt(_pos) == 0x2B /* + */ ||
              source.codeUnitAt(_pos) == 0x2D /* - */)) {
        _pos++;
      }
      if (_pos >= source.length || !_isDigit(source.codeUnitAt(_pos))) {
        throw FormatException('Expected exponent digit', source, _pos);
      }
      while (_pos < source.length && _isDigit(source.codeUnitAt(_pos))) {
        _pos++;
      }
    }

    return LosslessJsonNumber.fromRaw(source.substring(start, _pos));
  }

  void _enterContainer() {
    _depth++;
    if (_depth > _maxDepth) {
      throw FormatException('JSON nesting depth exceeded', source, _pos);
    }
  }

  void _skipWhitespace() {
    while (_pos < source.length) {
      final code = source.codeUnitAt(_pos);
      if (code == 0x20 || code == 0x09 || code == 0x0A || code == 0x0D) {
        _pos++;
      } else {
        break;
      }
    }
  }
}
