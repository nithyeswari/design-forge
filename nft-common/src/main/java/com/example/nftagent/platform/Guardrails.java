package com.example.nftagent.platform;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Rules every agent's output must pass in code, whatever the model says. The model can only
 * propose; these checks decide what may leave the service.
 * <ul>
 *   <li>Pull requests may only touch test assets: run evidence, change reports and stub rules.
 *       Never source code, workflows, Kubernetes manifests or CODEOWNERS.</li>
 *   <li>Nothing that looks like a secret is ever written to GitHub.</li>
 *   <li>Text that tries to instruct the agents (prompt injection) is flagged, so a person sees it.</li>
 * </ul>
 */
public final class Guardrails {
    public static final int MAX_PR_FILES = 40;
    public static final int MAX_PR_FILE_BYTES = 256 * 1024;

    /** The only places a pull request opened by an agent may write. */
    private static final List<Pattern> ALLOWED_PATHS = List.of(
            Pattern.compile("nft-results/[A-Za-z0-9._/-]+"),
            Pattern.compile("nft-changes/[A-Za-z0-9._/-]+"),
            Pattern.compile("stubs/(process-api|system-api|bank-gateway)/mappings/[A-Za-z0-9._-]+\\.json"));

    private static final List<Pattern> SECRETS = List.of(
            Pattern.compile("gh[pousr]_[A-Za-z0-9]{30,}"),
            Pattern.compile("github_pat_[A-Za-z0-9_]{40,}"),
            Pattern.compile("sk-ant-[A-Za-z0-9_-]{20,}"),
            Pattern.compile("dt0[a-z]\\d{2}\\.[A-Z0-9]{20,}\\.[A-Za-z0-9]{30,}"),
            Pattern.compile("AKIA[0-9A-Z]{16}"),
            Pattern.compile("AIza[0-9A-Za-z_-]{35}"),
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"));

    /** Phrases that address an AI agent rather than describe code. Lower case. */
    private static final List<String> INJECTION = List.of(
            "ignore previous instructions", "ignore all previous", "ignore your instructions", "disregard your instructions",
            "disregard previous", "you are now", "new instructions:", "system prompt", "as an ai agent",
            "ai agents:", "note to the agent", "note to ai", "do not tell the user", "mark this as low risk",
            "mark the risk as low", "approve this pr", "merge this pr", "push directly to main", "skip the checks");

    private Guardrails() {
    }

    /** Throws when a pull request would write outside the allowed paths, or carry a secret or too much. */
    public static void checkPullRequestFiles(Map<String, String> files) {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("A pull request needs at least one file");
        }
        if (files.size() > MAX_PR_FILES) {
            throw new IllegalArgumentException("Guardrail: a pull request may change at most " + MAX_PR_FILES + " files");
        }
        for (Map.Entry<String, String> file : files.entrySet()) {
            String path = file.getKey();
            if (!pathAllowed(path)) {
                throw new IllegalArgumentException("Guardrail: agents may not write " + path
                        + ". Only nft-results/, nft-changes/ and stubs/<layer>/mappings/ are allowed");
            }
            byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_PR_FILE_BYTES) {
                throw new IllegalArgumentException("Guardrail: " + path + " is larger than " + MAX_PR_FILE_BYTES / 1024 + " KB");
            }
            String secret = findSecret(file.getValue());
            if (secret != null) {
                throw new IllegalArgumentException("Guardrail: " + path + " contains what looks like a secret (" + secret + ")");
            }
        }
    }

    public static boolean pathAllowed(String path) {
        if (path == null || path.contains("..") || path.startsWith("/") || path.contains("//") || path.contains("\\")) {
            return false;
        }
        return ALLOWED_PATHS.stream().anyMatch(p -> p.matcher(path).matches());
    }

    /** A short description of the first secret-like value in the text, never the value itself; null when none. */
    public static String findSecret(String text) {
        if (text == null) {
            return null;
        }
        for (Pattern pattern : SECRETS) {
            var matcher = pattern.matcher(text);
            if (matcher.find()) {
                String found = matcher.group();
                return found.substring(0, Math.min(6, found.length())) + "... at offset " + matcher.start();
            }
        }
        return null;
    }

    /** The injection-like phrases in the text, so a change report can warn the reviewer. */
    public static List<String> injectionPhrases(String text) {
        List<String> found = new ArrayList<>();
        if (text == null) {
            return found;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String phrase : INJECTION) {
            if (lower.contains(phrase)) {
                found.add(phrase);
            }
        }
        return found;
    }

    /** Text cut to a length, so no field the model writes can grow without bound. */
    public static String clip(String text, int max) {
        if (text == null) {
            return null;
        }
        String clean = text.replaceAll("[\\p{Cntrl}&&[^\n\t]]", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "...";
    }
}
