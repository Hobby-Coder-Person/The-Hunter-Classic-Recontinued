package offline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal, dependency-free JSON parser/writer.
 *
 * Maps keep insertion order (LinkedHashMap) so rewritten files stay readable.
 * Numbers are kept as Long when integral, Double otherwise.
 */
public final class Json {

    private int pos;
    private final String src;

    private Json(String src) {
        this.src = src;
        this.pos = 0;
    }

    public static Object parse(String text) {
        Json p = new Json(text);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.pos != p.src.length()) {
            throw p.err("trailing content at offset " + p.pos);
        }
        return v;
    }

    public static String write(Object o, int indent) {
        StringBuilder sb = new StringBuilder(1 << 16);
        writeVal(sb, o, indent, 0);
        return sb.toString();
    }

    // ---------------------------------------------------------------- parser

    private Object value() {
        char c = peek();
        switch (c) {
            case '{': return obj();
            case '[': return arr();
            case '"': return str();
            case 't': expect("true");  return Boolean.TRUE;
            case 'f': expect("false"); return Boolean.FALSE;
            case 'n': expect("null");  return null;
            default:  return num();
        }
    }

    private Map<String, Object> obj() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        pos++; // {
        ws();
        if (peek() == '}') { pos++; return m; }
        while (true) {
            ws();
            String key = str();
            ws();
            if (peek() != ':') throw err("expected ':'");
            pos++;
            ws();
            if (m.containsKey(key)) throw err("duplicate object key '" + key + "'");
            m.put(key, value());
            ws();
            char c = peek();
            if (c == ',') { pos++; continue; }
            if (c == '}') { pos++; return m; }
            throw err("expected ',' or '}'");
        }
    }

    private List<Object> arr() {
        List<Object> l = new ArrayList<Object>();
        pos++; // [
        ws();
        if (peek() == ']') { pos++; return l; }
        while (true) {
            ws();
            l.add(value());
            ws();
            char c = peek();
            if (c == ',') { pos++; continue; }
            if (c == ']') { pos++; return l; }
            throw err("expected ',' or ']'");
        }
    }

    private String str() {
        if (peek() != '"') throw err("expected string");
        pos++;
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= src.length()) throw err("unterminated string");
            char c = src.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c == '\\') {
                if (pos >= src.length()) throw err("unterminated escape");
                char e = src.charAt(pos++);
                switch (e) {
                    case '"':  sb.append('"');  break;
                    case '\\': sb.append('\\'); break;
                    case '/':  sb.append('/');  break;
                    case 'b':  sb.append('\b'); break;
                    case 'f':  sb.append('\f'); break;
                    case 'n':  sb.append('\n'); break;
                    case 'r':  sb.append('\r'); break;
                    case 't':  sb.append('\t'); break;
                    case 'u':
                        if (pos + 4 > src.length() || !src.substring(pos, pos + 4).matches("[0-9a-fA-F]{4}"))
                            throw err("invalid unicode escape");
                        sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                        pos += 4;
                        break;
                    default: throw err("bad escape \\" + e);
                }
            } else {
                if (c < 0x20) throw err("unescaped control character");
                sb.append(c);
            }
        }
    }

    private Object num() {
        int start = pos;
        while (pos < src.length() && "-+.eE0123456789".indexOf(src.charAt(pos)) >= 0) pos++;
        String tok = src.substring(start, pos);
        if (tok.isEmpty()) throw err("unexpected char '" + peek() + "'");
        if (!tok.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw err("invalid number");
        if (tok.indexOf('.') < 0 && tok.indexOf('e') < 0 && tok.indexOf('E') < 0) {
            try { return Long.valueOf(tok); } catch (NumberFormatException e) { throw err("integer out of range"); }
        }
        Double value = Double.valueOf(tok);
        if (!Double.isFinite(value)) throw err("number out of range");
        return value;
    }

    private void expect(String word) {
        if (!src.regionMatches(pos, word, 0, word.length())) throw err("expected " + word);
        pos += word.length();
    }

    private char peek() {
        if (pos >= src.length()) throw err("unexpected end of input");
        return src.charAt(pos);
    }

    private void ws() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++; else break;
        }
    }

    private IllegalArgumentException err(String msg) {
        return new IllegalArgumentException("JSON error: " + msg + " (near offset " + pos + ")");
    }

    // --------------------------------------------------------------- writer

    private static void writeVal(StringBuilder sb, Object o, int indent, int depth) {
        if (o == null)                       { sb.append("null"); }
        else if (o instanceof String)        { writeStr(sb, (String) o); }
        else if (o instanceof Boolean)       { sb.append(o.toString()); }
        else if (o instanceof Double || o instanceof Float) {
            if (!Double.isFinite(((Number) o).doubleValue())) throw new IllegalArgumentException("non-finite JSON number");
            sb.append(o.toString());
        }
        else if (o instanceof Number)        { sb.append(o.toString()); }
        else if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (m.isEmpty()) { sb.append("{}"); return; }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                nl(sb, indent, depth + 1);
                writeStr(sb, String.valueOf(e.getKey()));
                sb.append(indent > 0 ? ": " : ":");
                writeVal(sb, e.getValue(), indent, depth + 1);
            }
            nl(sb, indent, depth);
            sb.append('}');
        }
        else if (o instanceof List) {
            List<?> l = (List<?>) o;
            if (l.isEmpty()) { sb.append("[]"); return; }
            sb.append('[');
            boolean first = true;
            for (Object v : l) {
                if (!first) sb.append(',');
                first = false;
                nl(sb, indent, depth + 1);
                writeVal(sb, v, indent, depth + 1);
            }
            nl(sb, indent, depth);
            sb.append(']');
        }
        else throw new IllegalArgumentException("cannot serialize " + o.getClass());
    }

    private static void nl(StringBuilder sb, int indent, int depth) {
        if (indent <= 0) return;
        sb.append('\n');
        for (int i = 0; i < indent * depth; i++) sb.append(' ');
    }

    private static void writeStr(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }
}
