import 'dart:convert';

/// Standard JSON-RPC 2.0 error codes plus Bothy app-server error codes.
abstract final class JsonRpcErrorCodes {
  static const int parseError = -32700;
  static const int invalidRequest = -32600;
  static const int methodNotFound = -32601;
  static const int invalidParams = -32602;
  static const int internalError = -32603;

  static const int rejected = -32001;
  static const int notInitialized = -32002;
  static const int connectionClosed = -32003;
  static const int storageFailed = -32004;
}

/// Preserves exact wire JSON-RPC ID type (`int` vs `String`) so `1` and `"1"` never collide.
class JsonRpcId {
  const JsonRpcId.integer(int value)
      : raw = value,
        isString = false;

  const JsonRpcId.string(String value)
      : raw = value,
        isString = true;

  final Object raw;
  final bool isString;

  /// Collision-free map key distinguishing numeric and string IDs.
  String get key => isString ? 's:$raw' : 'n:$raw';

  static JsonRpcId? tryParse(Object? value) {
    if (value is int) return JsonRpcId.integer(value);
    if (value is num && value == value.toInt()) {
      return JsonRpcId.integer(value.toInt());
    }
    if (value is String) return JsonRpcId.string(value);
    return null;
  }

  @override
  bool operator ==(Object other) =>
      other is JsonRpcId && other.isString == isString && other.raw == raw;

  @override
  int get hashCode => Object.hash(isString, raw);

  @override
  String toString() => isString ? '"$raw"' : '$raw';
}

/// Wire error object carried on a failed JSON-RPC response.
class JsonRpcError {
  const JsonRpcError({
    required this.code,
    required this.message,
    this.data,
  });

  final int code;
  final String message;
  final Object? data;

  factory JsonRpcError.fromJson(Map<String, Object?> json) {
    return JsonRpcError(
      code: (json['code'] as num?)?.toInt() ?? JsonRpcErrorCodes.internalError,
      message: json['message']?.toString() ?? '',
      data: json['data'],
    );
  }

  Map<String, Object?> toJson() => <String, Object?>{
        'code': code,
        'message': message,
        if (data != null) 'data': data,
      };
}

/// Distinguishes explicit remote JSON-RPC rejections from local client/transport failures.
enum JsonRpcErrorOrigin {
  /// Explicit JSON-RPC error response received from the remote peer.
  remote,

  /// Local encoding or parameter validation error before any frame was transmitted.
  localValidation,

  /// Local timeout while sending or awaiting the remote peer's response (outcome uncertain).
  timeout,

  /// Local transport or connection failure (outcome uncertain if the request may have been sent).
  transport,
}

/// Exception thrown on JSON-RPC protocol errors or returned by reverse-RPC handlers.
class JsonRpcException implements Exception {
  const JsonRpcException(
    this.code,
    this.message, {
    this.data,
    this.origin = JsonRpcErrorOrigin.remote,
  });

  final int code;
  final String message;
  final Object? data;
  final JsonRpcErrorOrigin origin;

  /// True when the server explicitly returned a JSON-RPC error response.
  bool get isRemoteRejection => origin == JsonRpcErrorOrigin.remote;

  /// True when delivery or application status is unknown (timeout or transport error).
  bool get isUncertainDelivery =>
      origin == JsonRpcErrorOrigin.timeout ||
      origin == JsonRpcErrorOrigin.transport;

  JsonRpcError toError() => JsonRpcError(code: code, message: message, data: data);

  @override
  String toString() => 'JsonRpcException($code): $message';
}

/// One message on the wire (JSON-RPC 2.0 without `"jsonrpc"`).
sealed class JsonRpcMessage {
  const JsonRpcMessage();
}

final class JsonRpcRequest extends JsonRpcMessage {
  const JsonRpcRequest({
    required this.id,
    required this.method,
    this.params,
  });

  final JsonRpcId id;
  final String method;
  final Object? params;
}

final class JsonRpcNotification extends JsonRpcMessage {
  const JsonRpcNotification({
    required this.method,
    this.params,
  });

  final String method;
  final Object? params;
}

final class JsonRpcResponse extends JsonRpcMessage {
  const JsonRpcResponse.result({
    required this.id,
    this.result,
  }) : error = null;

  const JsonRpcResponse.error({
    required this.id,
    required JsonRpcError this.error,
  }) : result = null;

  final JsonRpcId id;
  final Object? result;
  final JsonRpcError? error;

  bool get isError => error != null;
}

/// Encodes and decodes Bothy JSON-RPC frames (strictly omitting `"jsonrpc"`).
abstract final class JsonRpcCodec {
  static String encode(JsonRpcMessage message) => jsonEncode(toJson(message));

  static Map<String, Object?> toJson(JsonRpcMessage message) {
    return switch (message) {
      JsonRpcRequest(:final id, :final method, :final params) => <String, Object?>{
          'id': id.raw,
          'method': method,
          'params': ?params,
        },
      JsonRpcNotification(:final method, :final params) => <String, Object?>{
          'method': method,
          'params': ?params,
        },
      JsonRpcResponse(:final id, :final result, :final error) => error != null
          ? <String, Object?>{
              'id': id.raw,
              'error': error.toJson(),
            }
          : <String, Object?>{
              'id': id.raw,
              'result': result ?? const <String, Object?>{},
            },
    };
  }

  static JsonRpcMessage decode(String frame) {
    final Object? decoded;
    try {
      decoded = jsonDecode(frame);
    } on FormatException catch (error) {
      throw JsonRpcException(
        JsonRpcErrorCodes.parseError,
        'Invalid JSON frame: ${error.message}',
      );
    }
    if (decoded is! Map<Object?, Object?>) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.invalidRequest,
        'JSON-RPC message must be a JSON object.',
      );
    }
    final map = asJsonMap(decoded);
    return fromJson(map);
  }

  static JsonRpcMessage fromJson(Map<String, Object?> json) {
    final rawId = json['id'];
    final id = rawId == null ? null : JsonRpcId.tryParse(rawId);
    if (rawId != null && id == null) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.invalidRequest,
        'id must be an integer or string.',
      );
    }

    final rawMethod = json['method'];
    if (rawMethod != null && rawMethod is! String) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.invalidRequest,
        'method must be a string.',
      );
    }
    final method = rawMethod as String?;
    final params = json['params'];

    if (method != null && id != null) {
      return JsonRpcRequest(id: id, method: method, params: params);
    }
    if (method != null) {
      return JsonRpcNotification(method: method, params: params);
    }
    if (id != null && json['error'] != null) {
      final rawError = json['error'];
      if (rawError is! Map<Object?, Object?>) {
        throw const JsonRpcException(
          JsonRpcErrorCodes.invalidRequest,
          'error must be an object.',
        );
      }
      return JsonRpcResponse.error(
        id: id,
        error: JsonRpcError.fromJson(asJsonMap(rawError)),
      );
    }
    if (id != null && json.containsKey('result')) {
      return JsonRpcResponse.result(id: id, result: json['result']);
    }
    throw const JsonRpcException(
      JsonRpcErrorCodes.invalidRequest,
      'Message is neither request, notification, nor response.',
    );
  }
}

/// Safely converts an untyped decoded map into `Map<String, Object?>`.
Map<String, Object?> asJsonMap(Object? value) {
  if (value is Map<String, Object?>) return value;
  if (value is Map<Object?, Object?>) {
    return value.map((Object? k, Object? v) => MapEntry('$k', v));
  }
  return const <String, Object?>{};
}

/// Safely converts an untyped decoded list into `List<Object?>`.
List<Object?> asJsonList(Object? value) {
  if (value is List<Object?>) return value;
  return const <Object?>[];
}

/// Safely reads an integer from JSON (`num` or numeric string fallback).
int? asInt(Object? value) {
  if (value is int) return value;
  if (value is num) return value.toInt();
  if (value is String) return int.tryParse(value);
  return null;
}

/// Safely reads a double from JSON (`num` or numeric string fallback).
double? asDouble(Object? value) {
  if (value is double) return value;
  if (value is num) return value.toDouble();
  if (value is String) return double.tryParse(value);
  return null;
}
