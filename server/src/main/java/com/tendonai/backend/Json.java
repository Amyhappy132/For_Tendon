package com.tendonai.backend;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 零依赖 JSON 编解码：够用即可，避免为了几个接口引入整个框架。 */
public final class Json {
    private Json() {}

    public static String str(Object v) {
        StringBuilder b = new StringBuilder();
        write(v, b);
        return b.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(Object v, StringBuilder b) {
        if (v == null) {
            b.append("null");
        } else if (v instanceof String s) {
            quote(s, b);
        } else if (v instanceof Number || v instanceof Boolean) {
            b.append(v);
        } else if (v instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                quote(String.valueOf(e.getKey()), b);
                b.append(':');
                write(e.getValue(), b);
            }
            b.append('}');
        } else if (v instanceof Iterable<?> it) {
            b.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) b.append(',');
                first = false;
                write(o, b);
            }
            b.append(']');
        } else {
            quote(String.valueOf(v), b);
        }
    }

    private static void quote(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        b.append('"');
    }

    public static Object parse(String text) {
        Parser p = new Parser(text);
        Object v = p.value();
        p.ws();
        if (p.pos < p.text.length()) throw new IllegalArgumentException("JSON 尾部有多余内容");
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return new LinkedHashMap<>();
    }

    public static String string(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        return v == null ? def : String.valueOf(v);
    }

    public static boolean bool(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    private static final class Parser {
        final String text;
        int pos;

        Parser(String text) { this.text = text; }

        void ws() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }

        Object value() {
            ws();
            if (pos >= text.length()) throw new IllegalArgumentException("JSON 不完整");
            char c = text.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't' || c == 'f') return literal();
            if (c == 'n') {
                expect("null");
                return null;
            }
            return number();
        }

        Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++;
            ws();
            if (peek('}')) { pos++; return m; }
            while (true) {
                ws();
                String k = string();
                ws();
                if (!peek(':')) throw new IllegalArgumentException("期望 ':' @" + pos);
                pos++;
                m.put(k, value());
                ws();
                if (peek(',')) { pos++; continue; }
                if (peek('}')) { pos++; break; }
                throw new IllegalArgumentException("期望 ',' 或 '}' @" + pos);
            }
            return m;
        }

        List<Object> array() {
            List<Object> a = new ArrayList<>();
            pos++;
            ws();
            if (peek(']')) { pos++; return a; }
            while (true) {
                a.add(value());
                ws();
                if (peek(',')) { pos++; continue; }
                if (peek(']')) { pos++; break; }
                throw new IllegalArgumentException("期望 ',' 或 ']' @" + pos);
            }
            return a;
        }

        String string() {
            ws();
            if (!peek('"')) throw new IllegalArgumentException("期望字符串 @" + pos);
            pos++;
            StringBuilder b = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (pos >= text.length()) break;
                    char e = text.charAt(pos++);
                    switch (e) {
                        case '"', '\\', '/' -> b.append(e);
                        case 'n' -> b.append('\n');
                        case 'r' -> b.append('\r');
                        case 't' -> b.append('\t');
                        case 'b' -> b.append('\b');
                        case 'f' -> b.append('\f');
                        case 'u' -> {
                            if (pos + 4 > text.length()) throw new IllegalArgumentException("unicode 转义不完整");
                            b.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("非法转义 \\" + e);
                    }
                } else {
                    b.append(c);
                }
            }
            throw new IllegalArgumentException("字符串未闭合");
        }

        Object literal() {
            if (text.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (text.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            throw new IllegalArgumentException("非法字面量 @" + pos);
        }

        Number number() {
            int start = pos;
            while (pos < text.length() && (Character.isDigit(text.charAt(pos))
                    || "+-.eE".indexOf(text.charAt(pos)) >= 0)) pos++;
            if (start == pos) throw new IllegalArgumentException("期望数字 @" + pos);
            String s = text.substring(start, pos);
            try {
                return s.contains(".") || s.contains("e") || s.contains("E")
                        ? Double.parseDouble(s) : Long.parseLong(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("非法数字: " + s);
            }
        }

        boolean peek(char c) { return pos < text.length() && text.charAt(pos) == c; }

        void expect(String s) {
            if (!text.startsWith(s, pos)) throw new IllegalArgumentException("期望 " + s + " @" + pos);
            pos += s.length();
        }
    }
}
