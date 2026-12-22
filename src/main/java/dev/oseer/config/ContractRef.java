package dev.oseer.config;

import dev.oseer.json.Json;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Where the contract a recorded run was judged by actually lives.
 *
 * <p>Every follow-up command used to rebuild that path from the task id, as
 * {@code .oseer/tasks/<id>.yaml}. {@code oseer judge} keeps its compiled contract beside the
 * run evidence instead ({@code .oseer/runs/<run-id>.judge.yaml}), so the printed
 * {@code oseer run <id> --continue}, {@code approve --decision advance} and {@code oseer land}
 * all ended in "task not found". The run summary now names such a contract, and every
 * consumer asks here.</p>
 *
 * <p>Only the judge location is recorded and only that shape is believed when read back: a
 * summary is a file in the tree, and its text ends up in a command a person pastes.</p>
 */
public final class ContractRef {
    public static final String KEY = "contract_path";
    private static final String SUFFIX = ".judge.yaml";
    private static final Pattern JUDGE =
            Pattern.compile("\\.oseer/runs/[A-Za-z0-9._-]{1,120}\\.judge\\.yaml");

    private ContractRef() {}

    public static Path judgeFile(Path root, String runId) {
        return root.resolve(OverseerTree.EVIDENCE).resolve(runId + SUFFIX);
    }

    /** True for a contract {@code oseer judge} compiled into the evidence directory. */
    public static boolean isJudge(String relative) {
        return relative != null && JUDGE.matcher(relative).matches();
    }

    /** Name the contract in {@code summary} when its task id alone would not find it. */
    public static void record(Map<String, Object> summary, Path root, Path contract) {
        String relative = relative(root, contract);
        if (isJudge(relative)) summary.put(KEY, relative);
    }

    /** What {@code oseer run}, {@code validate} and {@link ConfigLoader#load} accept for this run. */
    public static String selector(Map<String, ?> summary) {
        String recorded = recorded(summary);
        if (recorded != null) return recorded;
        Object id = summary == null ? null : summary.get("task_id");
        return id == null ? "" : String.valueOf(id);
    }

    /** The contract file to name to a person, relative to the project root. */
    public static String file(Map<String, ?> summary) {
        String recorded = recorded(summary);
        if (recorded != null) return recorded;
        String id = selector(summary);
        return ".oseer/tasks/" + (id.isBlank() ? "<task>" : id) + ".yaml";
    }

    /** As {@link #selector(Map)}, read from the run's own summary; the task id when it has none. */
    public static String selector(Path root, String runId, String taskId) {
        try {
            Path summary = root.resolve(OverseerTree.EVIDENCE).resolve(runId).resolve("task-run.json");
            if (Files.isRegularFile(summary, LinkOption.NOFOLLOW_LINKS)) {
                String recorded = recorded(Json.parseObject(Files.readString(summary)));
                if (recorded != null) return recorded;
            }
        } catch (Exception unreadable) {
            // The task id is what every run before judge had.
        }
        return taskId;
    }

    static String relative(Path root, Path file) {
        if (root == null || file == null) return null;
        Path base = root.toAbsolutePath().normalize();
        Path target = file.toAbsolutePath().normalize();
        return target.startsWith(base) ? base.relativize(target).toString().replace('\\', '/') : null;
    }

    private static String recorded(Map<String, ?> summary) {
        return summary != null && summary.get(KEY) instanceof String path && isJudge(path) ? path : null;
    }
}
