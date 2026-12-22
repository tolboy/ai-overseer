package dev.oseer.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A content snapshot of the project's `.oseer` tree, taken before the first agent is
 * dispatched and compared against afterwards.
 *
 * This replaces hashing two files. The narrower check let an agent add a second task
 * contract, rewrite the policy a later stage reads, or delete a scenario file, and none of
 * those is the selected task's `project.yaml` or `task.yaml`. What has to be true is simpler
 * than the old rule and stronger: **nothing under `.oseer` changes while a run is in
 * flight** — a run cannot rewrite the terms it is judged by.
 *
 * `.oseer/runs` is excluded, and only that: it is the evidence Overseer itself is writing
 * while the run proceeds, so including it would make every check fail against itself. The one
 * file kept from it is the contract `oseer judge` compiled there for the run being pinned.
 *
 * Because that invariant is enforced first, everything else in `.oseer` is provably
 * unchanged by the time blast radius is measured. That is what lets those paths sit outside
 * the task's source scope without opening a hole: a project whose `.oseer` directory is not
 * committed no longer fails its own second task for the crime of having a contract on disk.
 */
public final class OverseerTree {

    public static final String DIRECTORY = ".oseer";
    public static final String EVIDENCE = ".oseer/runs";
    /**
     * Batch reports and per-entry logs `oseer batch` rewrites while its runs are in flight.
     * Like run evidence, Overseer writes them itself, so they are runtime state rather than
     * contract: counting them would fail a run started from the same checkout with
     * `contract_mutated` or convict a read-only reviewer of a write it never made.
     */
    public static final String BATCHES = ".oseer/batches";

    private OverseerTree() {}

    /** Relative path → SHA-256 of its bytes, for every configuration file under `.oseer`. */
    public static Map<String, String> snapshot(Path projectRoot) throws IOException {
        return snapshot(projectRoot, null);
    }

    /** Pin both hashes and byte-exact recovery copies before a writer can change the tree. */
    public static Map<String, String> snapshot(Path projectRoot, String runId) throws IOException {
        return snapshot(projectRoot, runId, null);
    }

    /**
     * As above, with the selected contract pinned even when it lives beside the evidence.
     *
     * `oseer judge` compiles its contract to `.oseer/runs/<run-id>.judge.yaml`. Left out with
     * the rest of the evidence, its goal and `prior_writers` were in no hash at all: a role
     * could rewrite them mid-run unnoticed, and a retry on an edited contract kept verdicts
     * reached under the old one.
     */
    public static Map<String, String> snapshot(Path projectRoot, String runId, Path selected)
            throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path oseer = root.resolve(DIRECTORY);
        Map<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(oseer)) return Map.copyOf(files);
        try (var paths = Files.walk(oseer)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                String relative = relative(root, file);
                if (isEvidence(relative) && !(ContractRef.isJudge(relative)
                        && relative.equals(ContractRef.relative(root, selected)))) continue;
                byte[] bytes = Files.readAllBytes(file);
                if (runId != null) {
                    Path copy = root.resolve(EVIDENCE).resolve(runId).resolve("contract").resolve(relative);
                    Files.createDirectories(copy.getParent());
                    Files.write(copy, bytes);
                }
                try {
                    files.put(relative, HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(bytes)));
                } catch (NoSuchAlgorithmException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }
        }
        if (runId != null) {
            Path contract = root.resolve(EVIDENCE).resolve(runId).resolve("contract");
            Files.createDirectories(contract);
            Files.writeString(contract.resolve("manifest.json"), dev.oseer.json.Json.write(files));
        }
        return Map.copyOf(files);
    }

    /**
     * Which configuration paths differ from the snapshot: modified, added or removed. An
     * addition counts, because a task file that did not exist when the run started is a term
     * nobody agreed to.
     */
    public static List<String> changedSince(Path projectRoot, Map<String, String> pinned)
            throws IOException {
        Path judged = pinned.keySet().stream().filter(ContractRef::isJudge).findFirst()
                .map(projectRoot::resolve).orElse(null);
        Map<String, String> now = snapshot(projectRoot, null, judged);
        Set<String> everything = new LinkedHashSet<>(pinned.keySet());
        everything.addAll(now.keySet());
        List<String> changed = new ArrayList<>();
        for (String path : everything) {
            String before = pinned.get(path);
            String after = now.get(path);
            if (before == null) changed.add(path + " (added)");
            else if (after == null) changed.add(path + " (removed)");
            else if (!before.equals(after)) changed.add(path + " (modified)");
        }
        return List.copyOf(changed);
    }

    /** One stable hash of the whole snapshot, for the run summary and the evidence report. */
    public static String digest(Map<String, String> snapshot) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        for (Map.Entry<String, String> entry : new TreeMap<>(snapshot).entrySet()) {
            digest.update(entry.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * The same snapshot with one file's bytes replaced by a hash of only the part of it a
     * verdict depends on.
     *
     * Used for exactly one decision: whether a role's judgement from an earlier run still
     * describes this tree. {@link #digest} stays the answer to "has anything moved" and is
     * what a live run is fenced by; this is the answer to "has anything a reviewer read
     * moved", which is a narrower question and the only one worth asking after the run has
     * already stopped. The narrowing is confined to the selected task file — every other file
     * under `.oseer` still enters by its full content, so a rewritten policy or a deleted
     * scenario declines reuse exactly as before.
     *
     * @param taskFile         the selected task contract, relative to the project root
     * @param acceptanceOfTask {@link TaskSpec.ResolvedTask#acceptanceFingerprint()} for it
     */
    public static String acceptanceDigest(Map<String, String> snapshot, String taskFile,
                                          String acceptanceOfTask) {
        Map<String, String> surface = new TreeMap<>(snapshot);
        if (taskFile != null) surface.put(taskFile, acceptanceOfTask);
        return digest(surface);
    }

    /**
     * Paths a task's blast radius is measured over: the project's source, with Overseer's own
     * configuration removed. Sound only because a change to any of it has already failed the
     * run by this point.
     */
    public static Set<String> sourcePaths(Set<String> changed) {
        Set<String> paths = new LinkedHashSet<>();
        for (String path : changed) {
            if (path.equals(DIRECTORY) || path.startsWith(DIRECTORY + "/")) continue;
            paths.add(path);
        }
        return paths;
    }

    /** True for Overseer's own runtime output: run evidence and batch reports. */
    public static boolean isEvidence(String relative) {
        String path = relative.replace('\\', '/');
        return path.equals(EVIDENCE) || path.startsWith(EVIDENCE + "/")
                || path.equals(BATCHES) || path.startsWith(BATCHES + "/");
    }

    private static String relative(Path root, Path file) {
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** Kept so callers can report an empty snapshot without a null. */
    public static Map<String, String> none() { return new LinkedHashMap<>(); }
}
