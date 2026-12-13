package dev.oseer.dashboard;

import com.sun.net.httpserver.HttpExchange;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared HTTP response framing, security headers, CSRF token comparison, strict UTF-8 JSON
 * decoding, and URL-encoded form/query parsing for local dashboard and decision-page servers.
 */
final class HttpResponses {

    private static final OseerLog LOG = OseerLog.of(HttpResponses.class);

    static final String JSON_TYPE = "application/json; charset=utf-8";
    static final String HTML_TYPE = "text/html; charset=utf-8";
    static final String PLAIN_TYPE = "text/plain; charset=utf-8";

    private static final String DASHBOARD_CSP =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                    + "connect-src 'self'; img-src 'self'; frame-ancestors 'none'";

    private static final String DECISION_CSP =
            "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; "
                    + "form-action 'self'; frame-ancestors 'none'";

    record Response(int status, String contentType, String text, byte[] binary, String location) {

        static Response json(int status, Object payload) {
            return new Response(status, JSON_TYPE, Json.write(payload), null, null);
        }

        static Response jsonRaw(int status, String rawJson) {
            return new Response(status, JSON_TYPE, rawJson, null, null);
        }

        static Response html(int status, String html) {
            return new Response(status, HTML_TYPE, html, null, null);
        }

        static Response binary(int status, String contentType, byte[] bytes) {
            return new Response(status, contentType, "", bytes, null);
        }

        static Response redirect(String location) {
            return new Response(303, HTML_TYPE, "", null, location);
        }

        static Response noContent() {
            return new Response(204, JSON_TYPE, "", null, null);
        }
    }

    private HttpResponses() {}

    static boolean validLocalRequest(HttpExchange exchange, String authority) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        return authority.equals(host) && (origin == null || origin.equals("http://" + authority));
    }

    static boolean sameOrigin(HttpExchange exchange, String authority) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        return origin == null || origin.equals("http://" + authority);
    }

    static boolean tokensEqual(String expected, String supplied) {
        if (expected == null || supplied == null) return false;
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isJsonContentType(String suppliedType) {
        return suppliedType != null
                && "application/json".equalsIgnoreCase(suppliedType.split(";", 2)[0].trim());
    }

    /**
     * Decodes strict UTF-8 JSON without emitting parser diagnostics that might quote pasted
     * credentials. Returns {@code null} when malformed.
     */
    static Map<String, Object> parseStrictJsonObject(byte[] input) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(input)).toString();
            return Json.parseObject(json);
        } catch (RuntimeException | CharacterCodingException invalid) {
            LOG.debug("Rejected malformed JSON request payload (" + invalid.getClass().getSimpleName() + ")");
            return null;
        }
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> values = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return values;
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            if (equals <= 0) continue;
            values.put(
                    URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return values;
    }

    static Map<String, String> parseForm(String raw) {
        Map<String, String> values = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return values;
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int equals = pair.indexOf('=');
            String key = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
            String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            values.putIfAbsent(key, value);
        }
        return values;
    }

    static void sendDashboard(HttpExchange exchange, Response response) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", response.contentType());
        if (response.location() != null) {
            exchange.getResponseHeaders().set("Location", response.location());
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        // same-origin, not no-referrer: under no-referrer a browser sends `Origin: null` on a
        // form POST, validLocalRequest answers 403, and "Open decision" never opened (found
        // live on 2026-12-11). No referrer leaves for another origin either way.
        exchange.getResponseHeaders().set("Referrer-Policy", "same-origin");
        exchange.getResponseHeaders().set("Content-Security-Policy", DASHBOARD_CSP);
        byte[] bytes;
        if (response.binary() != null) {
            bytes = response.binary();
        } else {
            String body = response.contentType().startsWith("text/html")
                    ? Messages.render(response.text(), Messages.language(exchange))
                    : response.text();
            bytes = body.getBytes(StandardCharsets.UTF_8);
        }
        exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    static void sendDecisionText(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = Messages.render(body, Messages.language(exchange)).getBytes(StandardCharsets.UTF_8);
        sendDecisionBytes(exchange, status, contentType, bytes);
    }

    static void sendDecisionBytes(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy", DECISION_CSP);
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
