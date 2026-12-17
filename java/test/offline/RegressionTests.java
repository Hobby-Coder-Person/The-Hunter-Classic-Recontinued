package offline;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Standalone regression suite; synthetic profiles only, no network or game launch. */
public final class RegressionTests {
    private static int passed;
    private static Path temp;
    private interface Check { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        temp = Files.createTempDirectory("hunter-mod-tests-");
        try {
            test("equal-valued list elements use their positions", () -> {
                Map<String, Object> root = doc("{\"a\":[1,1,2]}");
                apply(root, "[{\"path\":\"a[*]\",\"value\":2}]");
                equal(root, doc("{\"a\":[2,2,2]}"));
            });
            test("indexed removal removes only the selected duplicate", () -> {
                Map<String, Object> root = doc("{\"a\":[1,1,2]}");
                apply(root, "[{\"op\":\"remove\",\"path\":\"a[1]\"}]");
                equal(root, doc("{\"a\":[1,2]}"));
            });
            test("wildcard removal does not skip shifted indices", () -> {
                Map<String, Object> root = doc("{\"a\":[1,1,2]}");
                apply(root, "[{\"op\":\"remove\",\"path\":\"a[*]\"}]");
                equal(root, doc("{\"a\":[]}"));
            });
            test("null fields and null list elements can be removed", () -> {
                Map<String, Object> root = doc("{\"a\":null,\"b\":[null,null]}");
                apply(root, "[{\"op\":\"remove\",\"path\":\"a\"},{\"op\":\"remove\",\"path\":\"b[1]\"}]");
                equal(root, doc("{\"b\":[null]}"));
            });
            test("wildcard inserts are independent objects", () -> {
                Map<String, Object> root = doc("{\"a\":[{},{}]}");
                apply(root, "[{\"path\":\"a[*].v\",\"value\":{\"x\":1}},{\"path\":\"a[0].v.x\",\"value\":2}]");
                equal(root, doc("{\"a\":[{\"v\":{\"x\":2}},{\"v\":{\"x\":1}}]}"));
            });
            test("failure halfway through wildcard rolls back", () -> {
                Map<String, Object> root = doc("{\"a\":[2,\"bad\"]}");
                Object before = Mods.copy(root);
                fails(() -> apply(root, "[{\"op\":\"scale\",\"path\":\"a[*]\",\"value\":3}]"), "scale requires numbers");
                equal(root, before);
            });
            test("failure in later mod rolls back earlier mods", () -> {
                File mods = mods("{\"id\":\"a\",\"patches\":[{\"path\":\"x\",\"value\":3}]}",
                        "{\"id\":\"b\",\"patches\":[{\"op\":\"scale\",\"path\":\"missing\",\"value\":2}]}");
                Map<String, Object> root = doc("{\"x\":1}");
                fails(() -> Mods.apply(root, Mods.discover(mods)), "no mods applied");
                equal(root, doc("{\"x\":1}"));
            });
            test("optional missing selector skips, type errors still fail", () -> {
                Map<String, Object> root = doc("{\"a\":[]}");
                apply(root, "[{\"path\":\"a[animal=moose].x\",\"value\":2,\"optional\":true}]");
                fails(() -> apply(root, "[{\"op\":\"scale\",\"path\":\"a\",\"value\":2,\"optional\":true}]"), "scale requires numbers");
            });
            test("filters select all matches and preserve literal dots", () -> {
                Map<String, Object> root = doc("{\"a\":[{\"k\":\"v.1\",\"n\":1},{\"k\":\"v.1\",\"n\":2},{\"k\":\"v\",\"n\":3}]}");
                apply(root, "[{\"op\":\"scale\",\"path\":\"a[k=v.1].n\",\"value\":2}]");
                equal(root, doc("{\"a\":[{\"k\":\"v.1\",\"n\":2},{\"k\":\"v.1\",\"n\":4},{\"k\":\"v\",\"n\":3}]}"));
            });
            test("dependencies precede priorities", () -> {
                List<Mods.Mod> order = Mods.ordered(Mods.discover(mods(
                        "{\"id\":\"child\",\"priority\":-10,\"requires\":[\"base\"],\"patches\":[]}",
                        "{\"id\":\"base\",\"priority\":10,\"patches\":[]}")));
                equal(order.get(0).id, "base");
            });
            test("priority and id break ready ties deterministically", () -> {
                List<Mods.Mod> order = Mods.ordered(Mods.discover(mods(
                        "{\"id\":\"z\",\"patches\":[]}", "{\"id\":\"a\",\"patches\":[]}",
                        "{\"id\":\"first\",\"priority\":-1,\"patches\":[]}")));
                equal(Arrays.asList(order.get(0).id, order.get(1).id, order.get(2).id), Arrays.asList("first", "a", "z"));
            });
            test("missing dependency and disabled dependency fail", () -> {
                fails(() -> Mods.ordered(Mods.discover(mods("{\"requires\":[\"absent\"],\"patches\":[]}"))), "requires enabled mod");
                fails(() -> Mods.ordered(Mods.discover(mods("{\"requires\":[\"base\"],\"patches\":[]}",
                        "{\"id\":\"base\",\"enabled\":false,\"patches\":[]}"))), "requires enabled mod");
            });
            test("cycle, conflict and duplicate ids fail", () -> {
                fails(() -> Mods.ordered(Mods.discover(mods("{\"id\":\"a\",\"loadAfter\":[\"b\"],\"patches\":[]}",
                        "{\"id\":\"b\",\"requires\":[\"a\"],\"patches\":[]}"))), "cycle");
                fails(() -> Mods.ordered(Mods.discover(mods("{\"id\":\"a\",\"conflicts\":[\"b\"],\"patches\":[]}",
                        "{\"id\":\"b\",\"patches\":[]}"))), "conflicts");
                fails(() -> Mods.ordered(Mods.discover(mods("{\"id\":\"a\",\"patches\":[]}",
                        "{\"id\":\"a\",\"patches\":[]}"))), "duplicate");
            });
            test("invalid manifests stay visible and fail closed", () -> {
                for (String source : Arrays.asList("[]", "{", "{\"enabled\":\"false\",\"patches\":[]}",
                        "{\"apiVersion\":2,\"patches\":[]}", "{\"patches\":[42]}",
                        "{\"patches\":[{\"op\":\"typo\",\"path\":\"a\",\"value\":1}]}")) {
                    List<Mods.Mod> found = Mods.discover(mods(source));
                    equal(found.size(), 1);
                    if (found.get(0).error == null) throw new AssertionError("invalid manifest accepted");
                    fails(() -> Mods.ordered(found), "");
                }
            });
            test("malformed paths fail", () -> {
                for (String path : Arrays.asList("", ".a", "a.", "a..b", "a[", "a]", "a[-1]", "a[]", "a[0][1]", "a[0]tail", "a[[1]]")) {
                    fails(() -> Mods.split(path), "");
                }
            });
            test("test precondition and strict merge/add types", () -> {
                Map<String, Object> root = doc("{\"x\":1}");
                apply(root, "[{\"op\":\"test\",\"path\":\"x\",\"value\":1}]");
                fails(() -> apply(root, "[{\"op\":\"test\",\"path\":\"x\",\"value\":2}]"), "precondition failed");
                fails(() -> apply(root, "[{\"op\":\"merge\",\"path\":\"x\",\"value\":{}}]"), "requires objects");
                fails(() -> apply(root, "[{\"op\":\"add\",\"path\":\"x\",\"value\":2}]"), "requires an existing list");
            });
            test("integer scaling stays exact and detects overflow", () -> {
                Map<String, Object> root = doc("{\"x\":9007199254740993}");
                apply(root, "[{\"op\":\"scale\",\"path\":\"x\",\"value\":1}]");
                equal(root.get("x"), 9007199254740993L);
                fails(() -> apply(root, "[{\"op\":\"scale\",\"path\":\"x\",\"value\":10000}]"), "no mods applied");
            });
            test("preview preserves input and reusable patch values", () -> {
                File dir = mods("{\"patches\":[{\"path\":\"a\",\"value\":{\"x\":1}},{\"path\":\"a.x\",\"value\":2}]}");
                List<Mods.Mod> found = Mods.discover(dir);
                Map<String, Object> root = doc("{}");
                Object before = Mods.copy(found.get(0).patches);
                Mods.preview(root, found);
                equal(root, doc("{}"));
                Mods.apply(root, found);
                equal(found.get(0).patches, before);
            });
            test("same target across selector forms emits overlap warning", () -> {
                List<String> report = Mods.apply(doc("{\"a\":[{\"id\":1,\"x\":0}]}"), Mods.discover(mods(
                        "{\"id\":\"a\",\"patches\":[{\"path\":\"a[0].x\",\"value\":1}]}",
                        "{\"id\":\"b\",\"patches\":[{\"path\":\"a[id=1].x\",\"value\":2}]}")));
                if (!report.toString().contains("warning")) throw new AssertionError("missing conflict warning");
            });
            test("profile preview writes nothing; apply rebuilds; restore is exact", () -> {
                Path dir = Files.createDirectory(temp.resolve("profile"));
                File snap = dir.resolve("snapshot.json").toFile();
                byte[] original = "{ \"x\": 2 }\n".getBytes(StandardCharsets.UTF_8);
                Files.write(snap.toPath(), original);
                Unlocker u = new Unlocker(snap, mods("{\"patches\":[{\"op\":\"scale\",\"path\":\"x\",\"value\":3}]}"));
                u.preview(Unlocker.Options.none());
                equal(Files.readAllBytes(snap.toPath()), original);
                if (u.pristineFile().exists()) throw new AssertionError("preview created original");
                u.apply(Unlocker.Options.none());
                u.apply(Unlocker.Options.none());
                equal(doc(new String(Files.readAllBytes(snap.toPath()), StandardCharsets.UTF_8)), doc("{\"x\":6}"));
                u.restore();
                equal(Files.readAllBytes(snap.toPath()), original);
            });
            test("failed profile apply preserves both existing files", () -> {
                Path dir = Files.createDirectory(temp.resolve("failed-profile"));
                File snap = dir.resolve("snapshot.json").toFile();
                Files.write(snap.toPath(), "{\"x\":4}".getBytes(StandardCharsets.UTF_8));
                Unlocker u = new Unlocker(snap, mods("{\"patches\":[{\"op\":\"scale\",\"path\":\"bad\",\"value\":3}]}"));
                u.ensurePristine();
                byte[] before = Files.readAllBytes(snap.toPath());
                fails(() -> u.apply(Unlocker.Options.none()), "no mods applied");
                equal(Files.readAllBytes(snap.toPath()), before);
                equal(Files.readAllBytes(u.pristineFile().toPath()), before);
            });
            test("JSON rejects ambiguous or non-finite data", () -> {
                for (String source : Arrays.asList("01", "+1", "1.", "1e999", "9223372036854775808", "{\"a\":1,\"a\":2}", "\"broken", "\"raw\nline\"")) {
                    fails(() -> Json.parse(source), "JSON error");
                }
                fails(() -> Json.write(Double.NaN, 0), "non-finite");
                equal(Json.parse("-1.25e2"), -125.0);
            });
            System.out.println("PASS: " + passed + " regression groups");
        } finally {
            // Only remove the exact temporary tree created by this test run.
            try (java.util.stream.Stream<Path> paths = Files.walk(temp)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
            }
        }
    }

    private static void test(String name, Check check) throws Exception { check.run(); passed++; System.out.println("PASS " + name); }
    private static void fails(Check check, String message) throws Exception {
        try { check.run(); } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(message)) throw new AssertionError("wrong error: " + e.getMessage());
            return;
        }
        throw new AssertionError("expected failure: " + message);
    }
    private static void equal(Object a, Object b) {
        boolean same = a instanceof byte[] && b instanceof byte[] ? Arrays.equals((byte[]) a, (byte[]) b) : Objects.equals(a, b);
        if (!same) throw new AssertionError("expected " + b + ", got " + a);
    }
    private static Map<String, Object> doc(String source) { return Mods.object(Json.parse(source)); }
    private static void apply(Map<String, Object> root, String patches) throws Exception {
        Mods.apply(root, Mods.discover(mods("{\"patches\":" + patches + "}")));
    }
    private static File mods(String... sources) throws Exception {
        Path dir = Files.createTempDirectory(temp, "mods-");
        for (int i = 0; i < sources.length; i++) Files.write(dir.resolve(i + ".json"), sources[i].getBytes(StandardCharsets.UTF_8));
        return dir.toFile();
    }
}
