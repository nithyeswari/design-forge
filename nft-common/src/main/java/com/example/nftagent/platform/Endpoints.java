package com.example.nftagent.platform;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads JAX-RS endpoints out of Java source: a class with @Path serves them, an interface with
 * @RegisterRestClient calls them. Plain text matching, good enough for this code base's style.
 * The same class is in topology-agent.
 */
public final class Endpoints {
    public record Endpoint(String method, String path, String file, int line, String javaMethod, boolean serves) {
        public String describe() {
            return method + " " + path + " (" + file.substring(file.lastIndexOf('/') + 1) + ":" + line + ", "
                    + javaMethod + ")";
        }
    }

    private static final Pattern PATH = Pattern.compile("@Path\\(\"([^\"]*)\"\\)");
    private static final Pattern VERB = Pattern.compile("@(GET|POST|PUT|DELETE|PATCH)\\b");
    private static final Pattern TYPE = Pattern.compile("\\b(class|interface|record)\\s+\\w+");
    private static final Pattern METHOD = Pattern.compile("\\b(\\w+)\\s*\\(");
    private static final Set<String> NOT_METHODS = Set.of("if", "for", "while", "switch", "return", "new", "catch");
    /** Case labels like case "tok_declined" ->: the values a component treats specially. */
    private static final Pattern CASE_LABEL = Pattern.compile("case\\s+\"([^\"]+)\"");

    private Endpoints() {
    }

    public static List<Endpoint> extract(SourceCode source, List<String> paths) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (String path : paths) {
            source.content(path).ifPresent(text -> endpoints.addAll(extract(path, text)));
        }
        return endpoints;
    }

    public static List<Endpoint> extract(String file, String text) {
        List<Endpoint> endpoints = new ArrayList<>();
        if (!file.endsWith(".java")) {
            return endpoints;
        }
        String[] lines = text.split("\n", -1);
        String basePath = null;
        boolean inType = false;
        boolean serves = false;
        String pendingPath = null;
        String verb = null;
        boolean restClient = text.contains("@RegisterRestClient");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) {
                continue;
            }
            Matcher path = PATH.matcher(line);
            Matcher verbMatch = VERB.matcher(line);
            if (!inType) {
                if (path.find()) {
                    basePath = path.group(1);
                }
                Matcher type = TYPE.matcher(line);
                if (type.find() && !line.startsWith("@")) {
                    inType = true;
                    serves = type.group(1).equals("class");
                    if (!serves && !restClient) {
                        return endpoints;
                    }
                }
                continue;
            }
            if (path.find()) {
                pendingPath = path.group(1);
            }
            if (verbMatch.find()) {
                verb = verbMatch.group(1);
            }
            if (verb != null && !line.startsWith("@")) {
                Matcher method = METHOD.matcher(line);
                while (method.find()) {
                    if (!NOT_METHODS.contains(method.group(1))) {
                        endpoints.add(new Endpoint(verb, join(basePath, pendingPath), file, i + 1, method.group(1), serves));
                        break;
                    }
                }
                verb = null;
                pendingPath = null;
            }
        }
        return endpoints;
    }

    /** String values the code switches on, such as payment tokens. */
    public static Set<String> caseLabels(SourceCode source, List<String> paths) {
        Set<String> labels = new LinkedHashSet<>();
        for (String path : paths) {
            source.content(path).ifPresent(text -> {
                Matcher matcher = CASE_LABEL.matcher(text);
                while (matcher.find()) {
                    labels.add(matcher.group(1));
                }
            });
        }
        return labels;
    }

    static String join(String base, String path) {
        String joined = "/" + (base == null ? "" : base) + "/" + (path == null ? "" : path);
        joined = joined.replaceAll("/+", "/");
        return joined.length() > 1 && joined.endsWith("/") ? joined.substring(0, joined.length() - 1) : joined;
    }
}
