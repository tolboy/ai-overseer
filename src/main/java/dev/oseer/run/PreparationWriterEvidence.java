package dev.oseer.run;

import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;
import dev.oseer.role.RoleResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Records preparation writers against the contract bytes they produced. */
public final class PreparationWriterEvidence {
    private static final String FILE_NAME = "contract-writers.json";

    private PreparationWriterEvidence() {}

    static void record(Path root, String runId, String taskId, Path contract, RoleResolver.Writers writers)
            throws IOException {
        Path file = root.resolve(".oseer/runs").resolve(runId).resolve(FILE_NAME);
        JsonFile.writeAtomically(file, Map.of(
                "task_id", taskId,
                "contract_content_sha256", GitRepository.contentSha256(contract),
                "vendors", writers.vendors().stream().sorted().toList(),
                "profiles", writers.profiles().stream().sorted().toList(),
                "known", writers.known()));
    }

    /**
     * Returns null only when this task predates contract-bound evidence. A later edit of a
     * recorded contract leaves the writer set unknown until an exact revision is available.
     */
    public static RoleResolver.Writers find(Path root, String taskId, Path contract) {
        Path runs = root.resolve(".oseer/runs");
        if (!Files.isDirectory(runs)) return null;

        Set<String> vendors = new LinkedHashSet<>();
        Set<String> profiles = new LinkedHashSet<>();
        boolean sawTask = false;
        boolean matched = false;
        boolean known = true;
        try (var listed = Files.list(runs)) {
            String hash = GitRepository.contentSha256(contract);
            for (Path run : listed.filter(Files::isDirectory).toList()) {
                Path file = run.resolve(FILE_NAME);
                if (!Files.isRegularFile(file)) continue;
                Map<String, Object> body = Json.parseObjectStrictUtf8(Files.readAllBytes(file));
                if (!taskId.equals(body.get("task_id"))) continue;
                sawTask = true;
                if (!hash.equals(body.get("contract_content_sha256"))) continue;
                matched = true;
                boolean validVendors = readNames(body.get("vendors"), vendors);
                boolean validProfiles = readNames(body.get("profiles"), profiles);
                known &= Boolean.TRUE.equals(body.get("known")) && validVendors && validProfiles;
            }
        } catch (IOException | Json.JsonException unreadable) {
            return new RoleResolver.Writers(vendors, profiles, false, false);
        }
        return sawTask ? new RoleResolver.Writers(vendors, profiles, matched && known, false) : null;
    }

    private static boolean readNames(Object field, Set<String> names) {
        if (!(field instanceof List<?> items)) return false;
        for (Object item : items) {
            if (!(item instanceof String name) || name.isBlank()) return false;
            names.add(name);
        }
        return !items.isEmpty();
    }
}
