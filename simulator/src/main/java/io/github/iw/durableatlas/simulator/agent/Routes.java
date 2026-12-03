package io.github.iw.durableatlas.simulator.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The configuration keys of downstream services, as the analysis found them, and where the simulation points them. */
public final class Routes {
    /** No keys. */
    public static final Map<String, Map<String, String>> NONE = Map.of();

    /** The profiles a key is always set for, besides those its values name. */
    static final List<String> PROFILES = List.of("dev", "test", "prod");

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^:}]+)(?::([^}]*))?}");

    private Routes() {
    }

    /**
     * The inventory.json of an analysis: [path] itself, or the one in it, or the newest under it
     * (a `durable-atlas run` output keeps one per commit, in ir/&lt;commit&gt;/).
     */
    public static Path inventory(Path path) {
        if (Files.isRegularFile(path)) {
            return path;
        }
        if (!Files.isDirectory(path)) {
            return null;
        }
        try (Stream<Path> files = Files.find(path, 4, (p, a) -> a.isRegularFile() && p.getFileName().toString().equals("inventory.json"))) {
            return files.max(Comparator.comparing((Path p) -> {
                try {
                    return Files.getLastModifiedTime(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).thenComparing(Path::toString)).orElse(null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Each key that is the base of a request's target (`{key}/path`), with the values the analysis
     * found for it by profile ("" for none), in a fixed order.
     */
    public static Map<String, Map<String, String>> keys(Path inventory) {
        JsonNode root;
        try {
            root = new ObjectMapper().readTree(Files.readAllBytes(inventory));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, Map<String, String>> keys = new TreeMap<>();
        for (JsonNode activityInterface : root.path("activityInterfaces")) {
            for (JsonNode activity : activityInterface.path("activities")) {
                for (JsonNode request : activity.path("requests")) {
                    if (!request.path("kind").asText().equals("http")) {
                        continue;
                    }
                    String target = request.path("target").asText("");
                    for (JsonNode key : request.path("keys")) {
                        if (target.startsWith("{" + key.asText() + "}")) {
                            keys.computeIfAbsent(key.asText(), k -> new TreeMap<>());
                        }
                    }
                    for (JsonNode host : request.path("hosts")) {
                        String key = host.path("key").asText("");
                        if (!key.isEmpty() && target.startsWith("{" + key + "}")) {
                            keys.computeIfAbsent(key, k -> new TreeMap<>()).put(host.path("profile").asText(""), host.path("value").asText(""));
                        }
                    }
                }
            }
        }
        return keys;
    }

    /**
     * The system properties that point [key] at a listener on [port]: the key itself and the key for
     * each profile, each with the path of the value it has in that profile (or of its value for no
     * profile). System properties outrank the application's own files, and a profile's key outranks
     * the key without one.
     */
    public static Map<String, String> redirection(String key, Map<String, String> values, int port) {
        Map<String, String> properties = new LinkedHashMap<>();
        String plain = values.getOrDefault("", "");
        properties.put(key, "http://127.0.0.1:" + port + path(plain));
        Set<String> profiles = new LinkedHashSet<>(PROFILES);
        values.keySet().stream().filter(p -> !p.isEmpty()).sorted().forEach(profiles::add);
        for (String profile : profiles) {
            properties.put("%" + profile + "." + key, "http://127.0.0.1:" + port + path(values.getOrDefault(profile, plain)));
        }
        return properties;
    }

    /** `${NAME:default}` as the application's configuration reads it: the environment's value, else the default. */
    public static String expand(String value) {
        Matcher matcher = VARIABLE.matcher(value);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String found = System.getenv(matcher.group(1));
            String replacement = found != null ? found : matcher.group(2) != null ? matcher.group(2) : "";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** The path of a URL, without a trailing slash: `https://host:8443/api/` gives `/api`. */
    static String path(String value) {
        String url = expand(value);
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return "";
        }
        int slash = url.indexOf('/', scheme + 3);
        if (slash < 0) {
            return "";
        }
        String path = url.substring(slash);
        int cut = Stream.of(path.indexOf('?'), path.indexOf('#')).filter(i -> i >= 0).min(Integer::compare).orElse(path.length());
        path = path.substring(0, cut);
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }
}
