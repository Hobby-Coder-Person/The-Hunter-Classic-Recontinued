package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Data-only mod API v1. Enabled mods succeed together or leave the input unchanged. */
public final class Mods {
    private Mods() { }

    public static final class Mod {
        public final String id, name, description, author, version, error;
        public final boolean enabled;
        public final long priority;
        public final List<String> requires, loadAfter, conflicts;
        public final List<Object> patches;
        public final File file;

        private Mod(File file, String fallback, Map<String, Object> m, String error) {
            this.file = file;
            this.id = text(m, "id", fallback);
            this.name = text(m, "name", fallback);
            this.description = text(m, "description", "");
            this.author = text(m, "author", "");
            this.version = text(m, "version", "1.0.0");
            this.enabled = !Boolean.FALSE.equals(m.get("enabled"));
            this.priority = m.get("priority") instanceof Long ? (Long) m.get("priority") : 0;
            this.requires = strings(m.get("requires"));
            this.loadAfter = strings(m.get("loadAfter"));
            this.conflicts = strings(m.get("conflicts"));
            this.patches = m.get("patches") instanceof List
                    ? new ArrayList<Object>((List<?>) m.get("patches")) : new ArrayList<Object>();
            this.error = error;
        }

        @Override public String toString() {
            return (enabled ? "[on ] " : "[off] ") + name + " (" + id + ", " + version + ")"
                    + (error == null ? "" : " [INVALID: " + error + "]");
        }
    }

    /** Invalid manifests remain visible and block application when enabled. */
    public static List<Mod> discover(File dir) {
        List<Mod> out = new ArrayList<Mod>();
        File[] files = dir.listFiles();
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File child : files) {
            if (child.getName().endsWith(".schema.json")) continue;
            File file = child.isDirectory() ? new File(child, "mod.json")
                    : child.getName().endsWith(".json") ? child : null;
            if (file == null || !file.isFile()) continue;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            String error = null;
            try {
                String source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (source.startsWith("\uFEFF")) source = source.substring(1);
                Object parsed = Json.parse(source);
                require(parsed instanceof Map, "manifest must be an object");
                m = object(parsed);
                validate(m);
            } catch (IOException | RuntimeException e) { error = e.getMessage(); }
            out.add(new Mod(file, child.getName(), m, error));
        }
        return out;
    }

    /**
     * Turn a mod on or off by rewriting only its top-level "enabled" value,
     * so the author's layout and comments survive. The edit is proven by
     * parsing the result: it must differ from the original in "enabled" and
     * nowhere else, or the file is left alone.
     */
    public static void setEnabled(File manifest, boolean on) throws IOException {
        byte[] raw = Files.readAllBytes(manifest.toPath());
        String source = new String(raw, StandardCharsets.UTF_8);
        String bom = source.startsWith("﻿") ? "﻿" : "";
        String body = source.substring(bom.length());
        Map<String, Object> before = object(Json.parse(body));
        if (Boolean.valueOf(on).equals(before.get("enabled"))) return;

        String edited;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\"enabled\"\\s*:\\s*)(true|false)").matcher(body);
        if (before.containsKey("enabled") && m.find()) {
            edited = body.substring(0, m.start(2)) + on + body.substring(m.end(2));
        } else {
            int brace = body.indexOf('{');
            String nl = body.contains("\r\n") ? "\r\n" : "\n";
            edited = body.substring(0, brace + 1) + nl + "  \"enabled\": " + on + ","
                    + body.substring(brace + 1);
        }
        Map<String, Object> after;
        try {
            after = object(Json.parse(edited));
        } catch (RuntimeException e) {
            after = null;
        }
        Map<String, Object> expected = object(copy(before));
        expected.put("enabled", Boolean.valueOf(on));
        if (after == null || !Json.write(after, 0).equals(Json.write(reorder(expected, after), 0))) {
            // The textual edit hit something else; fall back to a clean rewrite.
            edited = Json.write(expected, 2) + "\n";
        }
        File tmp = new File(manifest.getParentFile(), manifest.getName() + ".tmp");
        Files.write(tmp.toPath(), (bom + edited).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), manifest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** expected's entries in actual's key order, so serialisations are comparable. */
    private static Map<String, Object> reorder(Map<String, Object> expected, Map<String, Object> actual) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (String k : actual.keySet()) if (expected.containsKey(k)) out.put(k, expected.get(k));
        for (Map.Entry<String, Object> e : expected.entrySet()) if (!out.containsKey(e.getKey())) out.put(e.getKey(), e.getValue());
        return out;
    }

    private static void validate(Map<String, Object> m) {
        if (m.containsKey("apiVersion")) require(Long.valueOf(1).equals(m.get("apiVersion")), "unsupported apiVersion (expected 1)");
        for (String key : Arrays.asList("id", "name", "description", "author", "version")) {
            if (m.containsKey(key)) require(m.get(key) instanceof String, key + " must be a string");
        }
        if (m.containsKey("id")) require(((String) m.get("id")).matches("[A-Za-z0-9][A-Za-z0-9._-]*"), "invalid id");
        if (m.containsKey("enabled")) require(m.get("enabled") instanceof Boolean, "enabled must be boolean");
        if (m.containsKey("priority")) require(m.get("priority") instanceof Long, "priority must be an integer");
        for (String key : Arrays.asList("requires", "loadAfter", "conflicts")) {
            if (!m.containsKey(key)) continue;
            require(m.get(key) instanceof List, key + " must be an array of mod ids");
            for (Object id : (List<?>) m.get(key)) require(id instanceof String && !((String) id).isEmpty(), key + " must contain nonempty strings");
        }
        require(m.get("patches") instanceof List, "patches must be an array");
        int n = 0;
        for (Object value : (List<?>) m.get("patches")) {
            n++;
            try {
                require(value instanceof Map, "patch must be an object");
                Map<String, Object> p = object(value);
                require(p.get("path") instanceof String, "path must be a string");
                split((String) p.get("path"));
                if (p.containsKey("op")) require(p.get("op") instanceof String, "op must be a string");
                String op = text(p, "op", "set");
                require(Arrays.asList("set", "merge", "scale", "add", "remove", "test").contains(op), "unknown op " + op);
                if (!op.equals("remove")) require(p.containsKey("value"), op + " requires value (null is allowed)");
                if (op.equals("merge")) require(p.get("value") instanceof Map, "merge value must be an object");
                if (op.equals("scale")) require(p.get("value") instanceof Number && Double.isFinite(((Number) p.get("value")).doubleValue()), "scale value must be finite numeric");
                if (p.containsKey("optional")) require(p.get("optional") instanceof Boolean, "optional must be boolean");
            } catch (RuntimeException e) { throw new IllegalArgumentException("patch " + n + ": " + e.getMessage()); }
        }
    }

    /** Dependencies precede priority; ties use the case-sensitive mod id. */
    public static List<Mod> ordered(List<Mod> mods) {
        Map<String, Mod> active = new TreeMap<String, Mod>();
        for (Mod mod : mods) {
            if (!mod.enabled) continue;
            require(mod.error == null, mod.id + ": " + mod.error);
            require(!active.containsKey(mod.id), "duplicate enabled mod id: " + mod.id);
            active.put(mod.id, mod);
        }
        for (Mod mod : active.values()) {
            for (String id : mod.requires) require(active.containsKey(id), mod.id + " requires enabled mod " + id);
            for (String id : mod.conflicts) require(!active.containsKey(id), mod.id + " conflicts with " + id);
        }
        List<Mod> result = new ArrayList<Mod>();
        Set<String> done = new HashSet<String>();
        Comparator<Mod> order = Comparator.comparingLong((Mod m) -> m.priority).thenComparing(m -> m.id);
        while (result.size() < active.size()) {
            List<Mod> ready = new ArrayList<Mod>();
            for (Mod mod : active.values()) {
                if (done.contains(mod.id) || !done.containsAll(mod.requires)) continue;
                boolean waiting = false;
                for (String id : mod.loadAfter) if (active.containsKey(id) && !done.contains(id)) waiting = true;
                if (!waiting) ready.add(mod);
            }
            require(!ready.isEmpty(), "mod dependency/loadAfter cycle: " + remaining(active.keySet(), done));
            Collections.sort(ready, order);
            Mod next = ready.get(0);
            result.add(next);
            done.add(next.id);
        }
        return result;
    }

    private static Set<String> remaining(Set<String> all, Set<String> done) {
        Set<String> rest = new TreeSet<String>(all);
        rest.removeAll(done);
        return rest;
    }

    /** Transaction across the enabled set, including failures inside wildcards. */
    public static List<String> apply(Map<String, Object> root, List<Mod> mods) {
        List<Mod> order = ordered(mods);
        Map<String, Object> working = object(copy(root));
        List<String> report = new ArrayList<String>();
        Map<String, String> writers = new HashMap<String, String>();
        for (Mod mod : order) {
            int n = 0;
            report.add(mod.id + " " + mod.version);
            for (Object value : mod.patches) {
                n++;
                Map<String, Object> p = object(value);
                String path = (String) p.get("path");
                String op = text(p, "op", "set");
                try {
                    List<Ref> refs = resolve(working, split(path), op.equals("set"));
                    if (refs.isEmpty()) {
                        require(Boolean.TRUE.equals(p.get("optional")), "path matched no targets");
                        report.add("  patch " + n + " " + path + ": skipped (optional, no targets)");
                        continue;
                    }
                    // Positions distinguish equal-valued siblings. Reverse removal preserves indices.
                    List<Ref> edits = new ArrayList<Ref>(refs);
                    if (op.equals("remove")) Collections.reverse(edits);
                    for (Ref ref : edits) edit(ref, op, p.get("value"));
                    report.add("  patch " + n + " " + op + " " + path + ": " + refs.size() + " target(s)");
                    if (!op.equals("test")) {
                        Set<String> overlaps = new TreeSet<String>();
                        for (Ref ref : refs) {
                            String prior = writers.put(ref.address, mod.id);
                            if (prior != null && !prior.equals(mod.id)) overlaps.add(prior);
                        }
                        if (!overlaps.isEmpty()) report.add("  warning: same target also written by " + overlaps);
                    }
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException(mod.id + " patch " + n + " (" + op + " " + path + "): "
                            + e.getMessage() + "; no mods applied", e);
                }
            }
        }
        root.clear();
        root.putAll(working);
        if (order.isEmpty()) report.add("No enabled mods.");
        return report;
    }

    /** Same operations without changing the caller's document. */
    public static List<String> preview(Map<String, Object> root, List<Mod> mods) {
        return apply(object(copy(root)), mods);
    }

    private static final class Ref {
        final Object parent;
        final String key, address;
        final int index;
        Ref(Object parent, String key, int index, String address) {
            this.parent = parent; this.key = key; this.index = index; this.address = address;
        }
        Object get() { return parent instanceof Map ? ((Map<?, ?>) parent).get(key) : ((List<?>) parent).get(index); }
        @SuppressWarnings("unchecked") void set(Object value) {
            if (parent instanceof Map) ((Map<String, Object>) parent).put(key, value);
            else ((List<Object>) parent).set(index, value);
        }
        void remove() {
            if (parent instanceof Map) ((Map<?, ?>) parent).remove(key);
            else ((List<?>) parent).remove(index);
        }
    }

    private static List<Ref> resolve(Object root, List<String> steps, boolean create) {
        List<Ref> current = new ArrayList<Ref>();
        Map<String, Object> holder = new LinkedHashMap<String, Object>();
        holder.put("root", root);
        current.add(new Ref(holder, "root", -1, ""));
        for (int s = 0; s < steps.size(); s++) {
            String step = steps.get(s);
            int bracket = step.indexOf('[');
            String key = bracket < 0 ? step : step.substring(0, bracket);
            String selector = bracket < 0 ? null : step.substring(bracket + 1, step.length() - 1);
            List<Ref> next = new ArrayList<Ref>();
            for (Ref base : current) {
                Object node = base.get();
                String address = base.address;
                if (!key.isEmpty()) {
                    if (!(node instanceof Map)) continue;
                    Map<?, ?> map = (Map<?, ?>) node;
                    if (!map.containsKey(key) && !(create && s == steps.size() - 1 && selector == null)) continue;
                    address += "/" + key.replace("~", "~0").replace("/", "~1");
                    Ref field = new Ref(node, key, -1, address);
                    if (selector == null) { next.add(field); continue; }
                    node = field.get();
                }
                if (!(node instanceof List)) continue;
                List<?> list = (List<?>) node;
                for (int i = 0; i < list.size(); i++) {
                    if (matches(list.get(i), i, selector)) next.add(new Ref(list, null, i, address + "/" + i));
                }
            }
            current = next;
        }
        return current;
    }

    private static boolean matches(Object value, int index, String selector) {
        if ("*".equals(selector)) return true;
        int ne = selector.indexOf("!=");
        if (ne > 0) {
            // [key!=value]: objects whose key is absent or holds a different value,
            // e.g. populations[reserve!=-1] for every population except the dogs.
            String key = selector.substring(0, ne);
            return value instanceof Map && (!((Map<?, ?>) value).containsKey(key)
                    || !selector.substring(ne + 2).equals(String.valueOf(((Map<?, ?>) value).get(key))));
        }
        int eq = selector.indexOf('=');
        if (eq > 0) {
            String key = selector.substring(0, eq);
            return value instanceof Map && ((Map<?, ?>) value).containsKey(key)
                    && selector.substring(eq + 1).equals(String.valueOf(((Map<?, ?>) value).get(key)));
        }
        return index == Integer.parseInt(selector);
    }

    @SuppressWarnings("unchecked")
    private static void edit(Ref ref, String op, Object value) {
        Object old = ref.get();
        if (op.equals("set")) ref.set(copy(value));
        else if (op.equals("remove")) ref.remove();
        else if (op.equals("test")) require(Objects.equals(old, value), "precondition failed");
        else if (op.equals("merge")) {
            require(old instanceof Map && value instanceof Map, "merge requires objects");
            ((Map<String, Object>) old).putAll(object(copy(value)));
        } else if (op.equals("add")) {
            require(old instanceof List, "add requires an existing list");
            ((List<Object>) old).add(copy(value));
        } else if (op.equals("scale")) {
            require(old instanceof Number && value instanceof Number, "scale requires numbers");
            if (old instanceof Long) {
                // Preserve large integers; use Math.round's tie direction without double conversion.
                java.math.BigDecimal product = new java.math.BigDecimal(old.toString()).multiply(new java.math.BigDecimal(value.toString()));
                ref.set(product.add(new java.math.BigDecimal("0.5")).setScale(0, java.math.RoundingMode.FLOOR).longValueExact());
            } else {
                double scaled = ((Number) old).doubleValue() * ((Number) value).doubleValue();
                require(Double.isFinite(scaled), "scale overflow");
                ref.set(scaled);
            }
        } else throw new IllegalArgumentException("unknown op " + op);
    }

    /** Dots inside selectors are literal. Invalid paths fail instead of silently matching. */
    static List<String> split(String path) {
        require(path != null && !path.isEmpty(), "empty path");
        List<String> steps = new ArrayList<String>();
        int start = 0, depth = 0;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '[') { require(depth == 0, "nested brackets"); depth = 1; }
            if (c == ']') { require(depth == 1, "unexpected ]"); depth = 0; }
            if (c == '.' && depth == 0) { steps.add(path.substring(start, i)); start = i + 1; }
        }
        require(depth == 0, "unclosed bracket");
        steps.add(path.substring(start));
        for (String step : steps) {
            require(!step.isEmpty(), "empty path segment");
            int b = step.indexOf('[');
            if (b < 0) continue;
            require(step.endsWith("]") && step.indexOf('[', b + 1) < 0 && step.indexOf(']') == step.length() - 1, "one selector per segment required");
            String sel = step.substring(b + 1, step.length() - 1);
            if (sel.equals("*") || sel.indexOf('=') > 0) continue;
            require(sel.matches("[0-9]+"), "invalid list selector");
            try { Integer.parseInt(sel); } catch (NumberFormatException e) { throw new IllegalArgumentException("index too large"); }
        }
        return steps;
    }

    static Object copy(Object value) {
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> e : object(value).entrySet()) result.put(e.getKey(), copy(e.getValue()));
            return result;
        }
        if (value instanceof List) {
            List<Object> result = new ArrayList<Object>();
            for (Object item : (List<?>) value) result.add(copy(item));
            return result;
        }
        return value;
    }

    @SuppressWarnings("unchecked") static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }
    private static String text(Map<String, Object> m, String key, String fallback) { return m.get(key) instanceof String ? (String) m.get(key) : fallback; }
    private static List<String> strings(Object value) {
        List<String> result = new ArrayList<String>();
        if (value instanceof List) for (Object v : (List<?>) value) if (v instanceof String) result.add((String) v);
        return result;
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}
