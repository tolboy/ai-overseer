package dev.oseer.execution;

import dev.oseer.config.Connection;
import dev.oseer.config.DecisionProfile;
import dev.oseer.config.Profile;
import dev.oseer.config.ServiceBinding;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static dev.oseer.execution.VendorCatalogLoader.Vendor;

/**
 * Vendor inventory and explicit diagnostics. Reading settings never authenticates or infers.
 * Delegates catalog loading, caching, and freshness checks to {@link VendorCatalogLoader}.
 */
public final class VendorSettingsService {

    private static final OseerLog LOG = OseerLog.of(VendorSettingsService.class);
    public static final String UNMAPPED = "cli-unmapped";

    private final Path home;
    private final Path project;
    private final ModelCheck checks;
    private final VendorCatalogLoader catalogLoader;
    private final Function<String, String> environment;
    private final Path cliHome;
    /** Vendors whose catalog this process refreshed. A file on disk is not that. */
    private final Set<String> refreshedLive = ConcurrentHashMap.newKeySet();

    public record CliCatalogResult(List<Map<String, Object>> models, String source,
                                   String fetchedAt, String freshness) {}

    @FunctionalInterface
    public interface CliMetadata {
        CliCatalogResult query(String client, String executable, Path project, Path cliHome) throws Exception;
    }

    record CatalogEfforts(Map<String, List<String>> levels, Map<String, String> deliveries,
                          String source, String fetchedAt) {}

    public VendorSettingsService(Path home, Path project, Function<String, String> environment) {
        this(home, project, environment, new ModelCheck(new ProcessRunner(), environment, null),
                Path.of(System.getProperty("user.home")));
    }

    public VendorSettingsService(Path home, Path project, Function<String, String> environment,
                                 ModelCheck checks, Path cliHome) {
        this(home, project, environment, checks, cliHome, CliModelCatalog::query);
    }

    public VendorSettingsService(Path home, Path project, Function<String, String> environment,
                                 ModelCheck checks, Path cliHome, CliMetadata cliMetadata) {
        this.home = Preconditions.requireNonNull(home, "home").toAbsolutePath().normalize();
        this.project = project;
        this.checks = Preconditions.requireNonNull(checks, "checks");
        this.environment = environment == null ? name -> null : environment;
        this.cliHome = cliHome;
        this.catalogLoader = new VendorCatalogLoader(project, cliHome, environment, cliMetadata);
    }

    public Map<String, Object> list() throws Exception {
        UserConfig user = UserConfig.load(home);
        List<Map<String, Object>> rows = new ArrayList<>();
        var evidence = CheckEvidence.current(home, user);
        for (Vendor vendor : inventory(user).values()) {
            rows.add(buildVendorRow(vendor, evidence));
        }
        return Map.of("vendors", rows, "detected", detectedClients(user));
    }

    /**
     * Subscription CLIs found on PATH that no profile uses yet, so the page can say "Claude Code is
     * installed" instead of offering nothing. A PATH scan in this process: no child, no sign-in
     * call, and a credentials file is reported only by existence, never opened.
     */
    List<Map<String, Object>> detectedClients(UserConfig user) {
        Set<String> used = new HashSet<>();
        for (Profile profile : user.profiles().values()) used.add(ServiceBinding.client(profile.command()));
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Map<String, Object>> setup = CliAutoSetup.status(home);
        for (String client : List.of("claude", "agy", "codex", "grok", "gemini")) {
            Map<String, Object> done = setup.get(client);
            // A CLI Overseer set up stays on the page while something about it needs a person.
            boolean attention = done != null && !"ready".equals(done.get("state"));
            if (used.contains(client) && !attention) continue;
            Path executable = onPath(client, environment);
            if (executable == null) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            if (done != null) {
                for (String key : List.of("state", "message", "profiles", "verified", "replaced_api_profiles", "checked_at")) {
                    if (done.get(key) != null) row.put("setup_" + key, done.get(key));
                }
            }
            row.put("client", client);
            String service = ServiceBinding.nativeService(client);
            row.put("service", service);
            row.put("label", VendorCatalogLoader.providerLabel(service));
            row.put("executable", executable.getFileName().toString());
            Path credentials = credentialsFile(client);
            row.put("sign_in_evidence", credentials != null && java.nio.file.Files.isRegularFile(credentials)
                    ? "credentials_file_present" : "unknown");
            row.put("next_step", "oseer setup");
            rows.add(row);
        }
        return rows;
    }

    private Path credentialsFile(String client) {
        return switch (client) {
            case "claude" -> {
                String configured = environment.apply("CLAUDE_CONFIG_DIR");
                yield (configured == null || configured.isBlank() ? cliHome.resolve(".claude") : Path.of(configured))
                        .resolve(".credentials.json");
            }
            case "codex" -> {
                String configured = environment.apply("CODEX_HOME");
                yield (configured == null || configured.isBlank() ? cliHome.resolve(".codex") : Path.of(configured))
                        .resolve("auth.json");
            }
            case "grok" -> cliHome.resolve(".grok").resolve("auth.json");
            default -> null;
        };
    }

    static Path onPath(String name, Function<String, String> environment) {
        String path = environment.apply("PATH");
        if (path == null) path = environment.apply("Path");
        if (path == null || path.isBlank()) return null;
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        List<String> suffixes = new ArrayList<>(List.of(""));
        if (windows) {
            String extensions = environment.apply("PATHEXT");
            for (String extension : (extensions == null ? ".COM;.EXE;.BAT;.CMD" : extensions).split(";")) {
                if (!extension.isBlank()) suffixes.add(extension.toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (String directory : path.split(java.io.File.pathSeparator)) {
            if (directory.isBlank()) continue;
            for (String suffix : suffixes) {
                try {
                    Path candidate = Path.of(directory.strip()).resolve(name + suffix);
                    if (java.nio.file.Files.isRegularFile(candidate)
                            && (windows || java.nio.file.Files.isExecutable(candidate))) return candidate;
                } catch (RuntimeException invalid) {
                    // A malformed PATH entry names no executable.
                }
            }
        }
        return null;
    }

    /**
     * Refreshes every vendor's model list. The dashboard calls this when it starts and every few
     * hours after, so a model a vendor ships today (gpt-6.3-astra on 2026-12-12) appears in the
     * board's lists without anyone pressing Refresh. Unmapped vendors are left alone.
     */
    public Map<String, Object> refreshAll() throws Exception {
        UserConfig user = UserConfig.load(home);
        Set<String> ids = new java.util.LinkedHashSet<>(inventory(user).keySet());
        ids.remove(UNMAPPED);
        if (ids.isEmpty()) return Map.of("ok", true, "code", "no_vendors", "results", List.of());
        return refresh(ids);
    }

    public Map<String, Object> refresh(Set<String> ids) throws Exception {
        UserConfig user = UserConfig.load(home);
        List<Vendor> vendors = selected(user, ids);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Vendor vendor : vendors) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("catalog refresh cancelled");
            }
            if (UNMAPPED.equals(vendor.id())) {
                rows.add(Map.of("vendor", vendor.id(), "status", "unavailable",
                        "code", "service_mapping_required", "models", List.of()));
                continue;
            }
            Map<String, Object> catalog;
            try {
                catalog = vendor.connection() == null
                        ? catalogLoader.loadCliCatalog(vendor)
                        : catalogLoader.loadApiCatalog(vendor.connection());
            } catch (Exception failure) {
                if (failure instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedException("catalog refresh cancelled");
                }
                LOG.debug("Catalog refresh failed for " + vendor.id(), failure);
                catalog = VendorCatalogLoader.unavailable("catalog_unavailable");
            }
            Map<String, Object> merged = mergeRefreshedCatalog(vendor, catalog);
            // A CLI cache or cli_metadata query is advisory. Only a live remote list
            // may later block a saved model that the list does not contain.
            if ("available".equals(merged.get("status")) && !Boolean.TRUE.equals(merged.get("stale"))
                    && "remote_metadata".equals(String.valueOf(merged.get("refresh_mode")))) {
                refreshedLive.add(vendor.id());
            } else {
                refreshedLive.remove(vendor.id());
            }
            ModelCheck.atomicWrite(cache(vendor.id(), "catalog"), Json.write(merged));
            rows.add(merged);
        }
        return Map.of("ok", true, "code", "vendor_catalogs_refreshed", "results", rows);
    }

    public Map<String, Object> check(Set<String> ids) throws Exception {
        UserConfig user = UserConfig.load(home);
        List<Vendor> vendors = selected(user, ids);
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean all = true;
        for (Vendor vendor : vendors) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("vendor check cancelled");
            }
            if (UNMAPPED.equals(vendor.id())) {
                rows.add(Map.of("vendor", vendor.id(), "ok", false,
                        "code", "service_mapping_required", "results", List.of()));
                all = false;
                continue;
            }
            Map<String, Object> report = vendor.connection() == null
                    ? checkCliVendor(user, vendor) : checkApiVendor(user, vendor);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("vendor", vendor.id());
            row.put("configuration", VendorCatalogLoader.configuration(vendor));
            row.put("ok", Boolean.TRUE.equals(report.get("ok")));
            row.put("code", report.get("code"));
            row.put("checked_at", Instant.now().toString());
            row.put("results", report.get("results"));
            if (report.get("accounts") != null) row.put("accounts", report.get("accounts"));
            row.put("scope", vendor.connection() == null
                    ? "cli_vendor_representative_model" : "configured_api_models");
            row.put("assumption", vendor.connection() == null
                    ? "One configured model answered per account of this service. Role launch channels are checked separately before execution."
                    : "Catalog listing does not prove model access; configured API models are checked individually.");
            ModelCheck.atomicWrite(cache(vendor.id(), "check"), Json.write(row));
            rows.add(row);
            all &= Boolean.TRUE.equals(report.get("ok"));
        }
        return Map.of("ok", all, "code", all ? "vendors_available" : "vendor_check_failed", "results", rows);
    }

    /** The configuration stamp a current catalog for this profile's service card must carry. */
    public static String catalogConfiguration(UserConfig user, Profile profile) {
        if (profile.connectionRef() != null) {
            Connection connection = user.connections().get(profile.connectionRef());
            return connection == null ? null : connection.fingerprint();
        }
        String id = displayVendorId(profile);
        return VendorCatalogLoader.hash(user.profiles().values().stream()
                .filter(p -> id.equals(displayVendorId(p)))
                .map(VendorSettingsService::vendorId)
                .distinct().sorted().toList().toString());
    }

    static CatalogEfforts catalogEfforts(Path home, UserConfig user, Profile profile) {
        return VendorCatalogLoader.catalogEfforts(home, user, profile);
    }

    public static String displayVendorId(Profile profile) {
        if (profile.connectionRef() != null) return "api-" + profile.connectionRef();
        ServiceBinding binding = ServiceBinding.of(profile);
        return binding.needsMapping() ? UNMAPPED : "cli-provider-" + binding.service();
    }

    /** Stable group identity separates CLI accounts/providers and Orca transport without exposing argv. */
    public static String vendorId(Profile profile) {
        if (profile.connectionRef() != null) return "api-" + profile.connectionRef();
        Set<String> selectors = Set.of("--profile", "--config", "-c", "--api-key", "--base-url",
                "--api-base", "--organization", "--project", "--auth-mode", "--auth-file",
                "--credential", "--endpoint");
        StringBuilder auth = new StringBuilder();
        List<String> args = profile.args();
        for (int index = 0; index < args.size(); index++) {
            String arg = args.get(index);
            int equals = arg.indexOf('=');
            if (equals > 0 && selectors.contains(arg.substring(0, equals))) {
                String value = arg.substring(equals + 1);
                if (!value.startsWith("model_reasoning_effort")) auth.append(arg).append(';');
            } else if (selectors.contains(arg) && index + 1 < args.size()) {
                String value = args.get(++index);
                if (!value.startsWith("model_reasoning_effort")) {
                    auth.append(arg).append('=').append(value).append(';');
                }
            }
        }
        ServiceBinding binding = ServiceBinding.of(profile);
        String service = binding.needsMapping()
                ? "unmapped:" + Profile.canonicalVendor(profile.modelVendor())
                : binding.service() + "/" + binding.account();
        return "cli-" + VendorCatalogLoader.hash(
                service + "|" + profile.command() + "|" + profile.runner() + "|" + auth).substring(0, 16);
    }

    public static Map<String, Object> apiModel(Connection connection, String id, String label, Map<?, ?> value) {
        return VendorCatalogLoader.apiModel(connection, id, label, value);
    }

    private Map<String, Object> buildVendorRow(Vendor vendor, Map<String, Map<String, Object>> evidence) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", vendor.id());
        row.put("kind", vendor.kind());
        row.put("provider", vendor.provider());
        row.put("label", vendor.label());
        row.put("profiles", vendor.profiles().stream().map(Profile::name).toList());
        row.put("classifier_profiles", vendor.classifiers().stream().map(DecisionProfile::name).toList());
        row.put("access_label", vendor.connection() != null ? "API"
                : UNMAPPED.equals(vendor.id()) ? "Service not specified" : "Via CLI");
        row.put("billing", "unknown");
        if (vendor.connection() == null) row.put("accounts", accounts(vendor));
        if (UNMAPPED.equals(vendor.id())) {
            row.put("mapping", vendor.profiles().stream().map(profile -> {
                ServiceBinding binding = ServiceBinding.of(profile);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("profile", profile.name());
                item.put("reason", binding.reason());
                item.put("suggested", binding.suggested());
                return item;
            }).toList());
        }
        row.put("enabled", vendor.connection() == null || vendor.connection().enabled());
        row.put("docs_url", VendorCatalogLoader.docs(vendor.provider()));

        String configStamp = VendorCatalogLoader.configuration(vendor);
        Map<String, Object> catalog = VendorCatalogLoader.readCache(cache(vendor.id(), "catalog"));
        if (catalog.isEmpty() || !Objects.equals(catalog.get("configuration"), configStamp)) {
            catalog = VendorCatalogLoader.unavailable("catalog_not_loaded");
        }
        catalog = VendorCatalogLoader.catalogView(catalog, vendor);
        // The in-memory flag is not enough: the row on disk must still be that remote
        // refresh and must still match this vendor's configuration stamp.
        if (refreshedLive.contains(vendor.id())
                && "remote_metadata".equals(String.valueOf(catalog.get("refresh_mode")))
                && "available".equals(catalog.get("status"))
                && !Boolean.TRUE.equals(catalog.get("stale"))
                && Objects.equals(catalog.get("configuration"), configStamp)) {
            catalog.put("refreshed_live", true);
        }
        row.put("catalog", catalog);

        Map<String, Map<String, Object>> models = new LinkedHashMap<>();
        if (catalog.get("models") instanceof List<?> cached) {
            for (Object value : cached) {
                if (value instanceof Map<?, ?> model && model.get("id") instanceof String id) {
                    models.put(id, Maps.copyMap(model));
                }
            }
        }
        for (Profile profile : vendor.profiles()) {
            if (profile.model() != null) {
                models.putIfAbsent(profile.model(), Map.of(
                        "id", profile.model(), "label", profile.model(),
                        "efforts", profile.effort() == null ? List.of() : List.of(profile.effort()),
                        "origin", "configured"));
            }
        }
        for (DecisionProfile profile : vendor.classifiers()) {
            models.putIfAbsent(profile.model(), Map.of(
                    "id", profile.model(), "label", profile.model(),
                    "efforts", List.of(), "origin", "configured", "kind", "classifier"));
        }

        Set<String> configured = new HashSet<>();
        vendor.profiles().stream().map(Profile::model).filter(Objects::nonNull).forEach(configured::add);
        vendor.classifiers().stream().map(DecisionProfile::model).forEach(configured::add);
        Set<String> removed = VendorCatalogLoader.ids(catalog.get("removed_models"));
        boolean known = "available".equals(catalog.get("status"))
                && !Boolean.TRUE.equals(catalog.get("stale"))
                && Boolean.TRUE.equals(catalog.get("refreshed_live"))
                && "current".equals(catalog.get("freshness"))
                && "remote_metadata".equals(catalog.get("refresh_mode"));
        for (Map.Entry<String, Map<String, Object>> entry : models.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>(entry.getValue());
            boolean listed = "catalog".equals(item.get("origin"));
            item.put("configured", configured.contains(entry.getKey()));
            item.put("catalog_status", !known ? "unknown"
                    : listed ? "listed" : removed.contains(entry.getKey()) ? "removed" : "missing");
            item.put("access_status", "not_checked");
            entry.setValue(item);
        }

        Map<String, Object> last = VendorCatalogLoader.readCache(cache(vendor.id(), "check"));
        if (Objects.equals(last.get("configuration"), configStamp)) row.put("check", last);
        Map<String, Object> status = CheckEvidence.status(vendor.profiles(), vendor.classifiers(), evidence);
        for (Map.Entry<String, Map<String, Object>> model : models.entrySet()) {
            Map<String, Object> answer = CheckEvidence.forModel(status, model.getKey());
            if (answer != null) {
                Map<String, Object> copy = new LinkedHashMap<>(model.getValue());
                copy.put("check", answer);
                copy.put("access_status", Boolean.TRUE.equals(answer.get("ok")) ? "answered" : "failed");
                model.setValue(copy);
            }
        }
        row.put("models", new ArrayList<>(models.values()));
        row.put("status", status);
        return row;
    }

    private Map<String, Object> mergeRefreshedCatalog(Vendor vendor, Map<String, Object> catalog) {
        String configStamp = VendorCatalogLoader.configuration(vendor);
        Map<String, Object> old = VendorCatalogLoader.readCache(cache(vendor.id(), "catalog"));
        if (!Objects.equals(old.get("configuration"), configStamp)) old = Map.of();

        Map<String, Object> result = new LinkedHashMap<>(catalog);
        result.put("vendor", vendor.id());
        result.put("configuration", configStamp);
        result.put("refreshed_at", Instant.now().toString());
        if (!"available".equals(result.get("status"))) {
            if (old.get("models") instanceof List<?> prior && !prior.isEmpty()) {
                result.put("models", prior);
                result.put("stale", true);
                for (String field : List.of("fetched_at", "source", "timestamp_source",
                        "cache_modified_at", "removed_models")) {
                    if (old.get(field) != null) result.put(field, old.get(field));
                }
            }
        } else {
            Set<String> current = VendorCatalogLoader.modelIds(result.get("models"));
            Set<String> removed = new LinkedHashSet<>(VendorCatalogLoader.ids(old.get("removed_models")));
            for (String previous : VendorCatalogLoader.modelIds(old.get("models"))) {
                if (!current.contains(previous)) removed.add(previous);
            }
            removed.removeAll(current);
            result.put("removed_models", new ArrayList<>(removed));
        }
        return new LinkedHashMap<>(VendorCatalogLoader.catalogView(result, vendor));
    }

    private Map<String, Object> checkCliVendor(UserConfig user, Vendor vendor) throws Exception {
        List<Object> attempts = new ArrayList<>();
        List<Object> accountRows = new ArrayList<>();
        boolean available = true;
        Map<String, List<Profile>> byAccount = new TreeMap<>();
        for (Profile profile : vendor.profiles()) {
            byAccount.computeIfAbsent(ServiceBinding.of(profile).account(), ignored -> new ArrayList<>())
                    .add(profile);
        }
        for (Map.Entry<String, List<Profile>> account : byAccount.entrySet()) {
            boolean answered = false;
            int attempted = 0;
            Set<String> seenModels = new HashSet<>();
            List<Profile> direct = account.getValue().stream().filter(p -> !"orca".equals(p.runner())).toList();
            List<Profile> candidates = direct.isEmpty() ? account.getValue() : direct;
            List<Profile> ordered = candidates.stream()
                    .sorted(Comparator.comparing((Profile p) -> !p.readOnly())
                            .thenComparing(p -> !p.verified())
                            .thenComparing(Profile::name))
                    .toList();
            for (Profile profile : ordered) {
                if (!seenModels.add(String.valueOf(profile.model()))) continue;
                Map<String, Object> attempt = checks.run(user, project, Set.of(profile.name()), ignored -> {});
                attempts.addAll(Maps.listOf(attempt.get("results")));
                attempted++;
                if (Boolean.TRUE.equals(attempt.get("ok"))) {
                    answered = true;
                    break;
                }
                if (attempted >= 2) break;
            }
            accountRows.add(Map.of("account", account.getKey(), "ok", answered));
            available &= answered;
        }
        return Map.of("ok", available,
                "code", available ? "check_passed" : "model_check_failed",
                "results", attempts, "accounts", accountRows);
    }

    private Map<String, Object> checkApiVendor(UserConfig user, Vendor vendor) throws Exception {
        Set<String> names = new LinkedHashSet<>();
        Map<String, Profile> byModel = new LinkedHashMap<>();
        vendor.profiles().stream()
                .sorted(Comparator.comparing(p -> !"api".equals(p.runner())))
                .forEach(p -> byModel.putIfAbsent(p.model(), p));
        byModel.values().forEach(p -> names.add(p.name()));
        vendor.classifiers().forEach(p -> names.add(p.name()));
        if (names.isEmpty()) {
            return Map.of("ok", false, "code", "vendor_model_required", "results", List.of());
        }
        return checks.run(user, project, names, ignored -> {});
    }

    private List<Vendor> selected(UserConfig user, Set<String> ids) throws Exception {
        if (ids == null || ids.isEmpty() || ids.size() > 64) {
            throw new IllegalArgumentException("select vendors");
        }
        Map<String, Vendor> inventory = inventory(user);
        List<Vendor> selected = new ArrayList<>();
        for (String id : ids) {
            if (!inventory.containsKey(id)) throw new IllegalArgumentException("vendor unavailable");
            selected.add(inventory.get(id));
        }
        return selected;
    }

    private Map<String, Vendor> inventory(UserConfig user) throws Exception {
        Map<String, Vendor> groups = new LinkedHashMap<>();
        for (Connection connection : user.connections().values()) {
            groups.put("api-" + connection.id(), new Vendor(
                    "api-" + connection.id(), "api", connection.provider(),
                    VendorCatalogLoader.providerLabel(connection.provider()),
                    connection, new ArrayList<>(), new ArrayList<>()));
        }
        for (Profile profile : user.profiles().values()) {
            String id = displayVendorId(profile);
            Vendor vendor = groups.get(id);
            if (vendor == null) {
                ServiceBinding binding = ServiceBinding.of(profile);
                vendor = binding.needsMapping()
                        ? new Vendor(id, "unmapped", null, "Service not specified", null,
                                new ArrayList<>(), new ArrayList<>())
                        : new Vendor(id, "cli", binding.service(),
                                VendorCatalogLoader.providerLabel(binding.service()), null,
                                new ArrayList<>(), new ArrayList<>());
                groups.put(id, vendor);
            }
            vendor.profiles().add(profile);
        }
        for (DecisionProfile profile : DecisionProfile.load(home).values()) {
            Vendor vendor = groups.get("api-" + profile.connection());
            if (vendor != null) vendor.classifiers().add(profile);
        }
        return groups;
    }

    private static List<Map<String, Object>> accounts(Vendor vendor) {
        Map<String, List<Profile>> accounts = new TreeMap<>();
        for (Profile profile : vendor.profiles()) {
            ServiceBinding binding = ServiceBinding.of(profile);
            accounts.computeIfAbsent(binding.needsMapping() ? "" : binding.account(),
                    ignored -> new ArrayList<>()).add(profile);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, List<Profile>> account : accounts.entrySet()) {
            if (account.getKey().isEmpty()) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", account.getKey());
            row.put("binding", account.getValue().stream()
                    .map(p -> ServiceBinding.of(p).source()).distinct().sorted().toList());
            row.put("profiles", account.getValue().stream().map(Profile::name).toList());
            rows.add(row);
        }
        return rows;
    }

    private Path cache(String id, String type) {
        return home.resolve("vendors").resolve(id + "-" + type + ".json");
    }
}
