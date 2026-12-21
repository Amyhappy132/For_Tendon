package com.tendonai.backend;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class HttpUtil {
    public static final String COOKIE = "TENON_SESSION";

    /**
     * CORS 白名单。
     * - 默认（配置为空）不输出任何跨域头：网页与 API 同源、App 不是浏览器，都不需要 CORS；
     * - 只有请求的 Origin 精确命中白名单才回显该 Origin 并允许携带 Cookie，
     *   不再输出 "Access-Control-Allow-Origin: * + Credentials" 这种任意站点可带的组合；
     * - 若确实要临时放开，配置 "*" 时会回显请求 Origin（仍不使用通配符）。
     */
    private static volatile List<String> corsOrigins = List.of();
    private static volatile boolean corsWildcard = false;

    private HttpUtil() {}

    public static void setCors(String raw) {
        String v = raw == null ? "" : raw.trim();
        if ("*".equals(v)) {
            corsOrigins = List.of();
            corsWildcard = true;
            return;
        }
        List<String> list = new ArrayList<>();
        if (!v.isEmpty()) {
            for (String s : v.split(",")) {
                String o = s.trim();
                if (!o.isEmpty()) list.add(o);
            }
        }
        corsOrigins = List.copyOf(list);
        corsWildcard = false;
    }

    public static void cors(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) return;
        boolean allowed = corsWildcard || corsOrigins.contains(origin);
        if (!allowed) return;
        ex.getResponseHeaders().add("Access-Control-Allow-Origin", origin);
        ex.getResponseHeaders().add("Vary", "Origin");
        ex.getResponseHeaders().add("Access-Control-Allow-Credentials", "true");
        ex.getResponseHeaders().add("Access-Control-Allow-Headers", "Content-Type, Authorization");
        ex.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
    }

    public static void json(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.str(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        cors(ex);
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) { os.write(bytes); }
    }

    public static void html(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        cors(ex);
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) { os.write(bytes); }
    }

    public static void redirect(HttpExchange ex, String location) throws IOException {
        ex.getResponseHeaders().set("Location", location);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        cors(ex);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    public static void file(HttpExchange ex, Path root, String relative) throws IOException {
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root.normalize()) || !Files.isRegularFile(path)) {
            html(ex, 404, "<h1>404</h1>");
            return;
        }
        String type = switch (extension(path)) {
            case ".html" -> "text/html; charset=utf-8";
            case ".css" -> "text/css; charset=utf-8";
            case ".js" -> "application/javascript; charset=utf-8";
            case ".json" -> "application/json; charset=utf-8";
            case ".svg" -> "image/svg+xml";
            case ".png" -> "image/png";
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".webp" -> "image/webp";
            case ".gif" -> "image/gif";
            case ".ico" -> "image/x-icon";
            case ".mp4" -> "video/mp4";
            case ".webm" -> "video/webm";
            default -> "application/octet-stream";
        };
        long size = Files.size(path);
        long from = 0;
        long to = size - 1;
        boolean partial = false;
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            try {
                if (dash > 0) {
                    from = Long.parseLong(spec.substring(0, dash).trim());
                    to = dash < spec.length() - 1
                            ? Math.min(size - 1, Long.parseLong(spec.substring(dash + 1).trim()))
                            : size - 1;
                } else if (dash == 0 && spec.length() > 1) {
                    long suffix = Long.parseLong(spec.substring(1).trim());
                    from = Math.max(0, size - suffix);
                    to = size - 1;
                }
                if (from < 0 || from >= size || from > to) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + size);
                    ex.sendResponseHeaders(416, -1);
                    return;
                }
                partial = true;
            } catch (NumberFormatException ignored) {
                from = 0;
                to = size - 1;
                partial = false;
            }
        }
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Accept-Ranges", "bytes");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        cors(ex);
        boolean head = "HEAD".equals(ex.getRequestMethod());
        long length = to - from + 1;
        if (partial) {
            ex.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + to + "/" + size);
            ex.sendResponseHeaders(206, head ? -1 : length);
        } else {
            ex.sendResponseHeaders(200, head ? -1 : size);
        }
        if (head) return;
        try (InputStream in = Files.newInputStream(path); var os = ex.getResponseBody()) {
            if (from > 0) in.skipNBytes(from);
            if (!partial) {
                in.transferTo(os);
            } else {
                long remaining = length;
                byte[] buf = new byte[8192];
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) break;
                    os.write(buf, 0, n);
                    remaining -= n;
                }
            }
        }
    }

    private static String extension(Path p) {
        String s = p.getFileName().toString();
        int i = s.lastIndexOf('.');
        return i < 0 ? "" : s.substring(i).toLowerCase();
    }

    public static String body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] bytes = in.readNBytes(64 * 1024);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    public static String cookie(HttpExchange ex, String name) {
        String raw = ex.getRequestHeaders().getFirst("Cookie");
        if (raw == null) return null;
        for (String part : raw.split(";")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && kv[0].equals(name)) return kv[1];
        }
        return null;
    }

    public static String ip(HttpExchange ex) {
        String forwarded = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return ex.getRemoteAddress().getAddress().getHostAddress();
    }

    /** API 便捷错误体。 */
    public static Map<String, Object> error(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", message);
        return m;
    }
}
