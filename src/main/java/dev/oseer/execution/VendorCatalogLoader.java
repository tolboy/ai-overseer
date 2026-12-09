package dev.oseer.execution;

import dev.oseer.config.Connection;
import dev.oseer.config.DecisionProfile;
import dev.oseer.config.Profile;
import dev.oseer.config.ServiceBinding;
import dev.oseer.config.UserConfig;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Loads, normalizes, and caches CLI and API vendor model catalogs with freshness accounting.
 */
final class VendorCatalogLoader {

    private static final OseerLog LOG = OseerLog.of(VendorCatalogLoader.class);
    private static final long MAX_CACHE_BYTES = 4L * 1024 * 1024;

    record Vendor(
            String id,
            String kind,
            String provider,
            String label,
            Connection connection,
            List<Profile> profiles,
            List<DecisionProfile> classifiers) {}

    private final Path project;
    private final Path cliHome;
    private final Function<String, String> environment;
    private final VendorSettingsService.CliMetadata cliMetadata;

    VendorCatalogLoader(Path project, Path cliHome, Function<String, String> environment,
                        VendorSettingsService.CliMetadata cliMetadata) {
        this.project = project;
        this.cliHome = Preconditions.requireNonNull(cliHome, "cliHome");
        this.environment = Preconditions.requireNonNull(environment, "environment");
        this.cliMetadata = Preconditions.requireNonNull(cliMetadata, "cliMetadata");
    }

    Map<String, Object> loadCliCatalog(Vendor vendor) throws Exception {
        boolean codex = "openai".equals(vendor.provider())
                && vendor.profiles().stream().allMatch(p -> "codex".equals(ServiceBinding.client(p.command())));
        boolean grok = "x-ai".equals(vendor.provider())
                && vendor.profiles().stream().allMatch(p -> "grok".equals(ServiceBinding.client(p.command())));
        boolean agy = "antigravity".equals(vendor.provider())
                && vendor.profiles().stream().allMatch(p -> "agy".equals(ServiceBinding.client(p.command())));
        boolean claude = "anthropic".equals(vendor.provider())
                && vendor.profiles().stream().allMatch(p -> "claude".equals(ServiceBinding.client(p.command())));
        if (agy || claude) return listedByCli(vendor, agy ? "agy" : "claude");
        if (!codex && !grok) return unavailable("catalog_not_supported");

        VendorSettingsService.CliCatalogResult metadata = null;
        boolean failed = false;
        String failureCode = null;
        try {
            metadata = cliMetadata.query(codex ? "codex" : "grok",
                    vendor.profiles().get(0).command(), project, cliHome);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("catalog refresh cancelled");
            }
            failed = true;
            if (unavailable instanceof CliModelCatalog.ProtocolFailure failure) {
                failureCode = failure.code();
            }
            LOG.debug("CLI metadata query failed for " + vendor.id(), unavailable);
        }

        if (codex && metadata != null) {
            Map<String, Map<String, Object>> models = new LinkedHashMap<>();
            for (Map<String, Object> item : metadata.models()) {
                if (Boolean.TRUE.equals(item.get("hidden"))) continue;
                String id = safe(item.get("model"));
                if (id == null) id = safe(item.get("id"));
                if (id != null) {
                    models.put(id, model(id, safe(item.get("displayName")),
                            efforts(item.get("supportedReasoningEfforts"), "reasoningEffort")));
                }
                if (models.size() >= 2000) break;
            }
            if (models.isEmpty()) return unavailable("catalog_response_invalid");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "available");
            result.put("source", "Codex CLI model/list");
            result.put("models", new ArrayList<>(models.values()));
            result.put("fetched_at", metadata.fetchedAt() == null ? Instant.now().toString() : metadata.fetchedAt());
            result.put("timestamp_source", "metadata_query");
            result.put("refresh_mode", "cli_metadata");
            result.put("freshness", "unknown");
            result.put("warning", "The installed CLI returned this list. The query does not guarantee "
                    + "an upstream cache refresh or model access.");
            return result;
        }

        Path root = cliHome.resolve(codex ? ".codex" : ".grok");
        if (codex) {
            String configured = environment.apply("CODEX_HOME");
            if (configured != null && !configured.isBlank()) root = Path.of(configured);
        }
        Path source = root.resolve("models_cache.json");
        if (!Files.isRegularFile(source) || Files.size(source) > MAX_CACHE_BYTES) {
            Map<String, Object> result = new LinkedHashMap<>(
                    unavailable(failed ? "catalog_cli_metadata_failed" : "catalog_cache_missing"));
            if (failureCode != null) result.put("refresh_failure_code", failureCode);
            return result;
        }

        Map<String, Object> data = Json.parseObject(Files.readString(source));
        List<Map<String, Object>> models = new ArrayList<>();
        if (codex && data.get("models") instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> model && !"hide".equals(model.get("visibility"))) {
                    String id = safe(model.get("slug"));
                    if (id != null) {
                        models.add(model(id, safe(model.get("display_name")),
                                efforts(model.get("supported_reasoning_levels"), "effort")));
                    }
                }
            }
        }
        if (grok && data.get("models") instanceof Map<?, ?> entries) {
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> value
                        && value.get("info") instanceof Map<?, ?> info
                        && !Boolean.TRUE.equals(info.get("hidden"))) {
                    String id = safe(info.get("id"));
                    if (id != null) {
                        models.add(model(id, safe(info.get("name")),
                                efforts(info.get("reasoning_efforts"), "value")));
                    }
                }
            }
        }
        if (models.isEmpty()) return unavailable("catalog_cache_invalid");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "available");
        result.put("source", metadata != null ? "Grok CLI models metadata"
                : codex ? "Codex CLI local model cache" : "Grok CLI local model cache");
        result.put("models", models);
        String fetched = safe(data.get("fetched_at"));
        if (fetched != null) result.put("fetched_at", fetched);
        result.put("cache_modified_at", Files.getLastModifiedTime(source).toInstant().toString());
        result.put("timestamp_source", "upstream_cache");
        result.put("refresh_mode", metadata != null ? "cli_metadata" : "local_cache");
        if (failed) {
            result.put("stale", true);
            result.put("refresh_code", "catalog_cli_metadata_failed");
        }
        if (failureCode != null) result.put("refresh_failure_code", failureCode);
        result.put("warning", failed
                ? "CLI metadata refresh failed; the last local cache is shown without claiming a current list."
                : metadata != null
                        ? "Grok models lists metadata and updates its cache; listing does not prove model access."
                        : "Only the local CLI cache was read. Its date does not prove that newer models are unavailable.");
        return result;
    }

    /** A CLI whose only model source is its own live answer: no cache file to fall back on. */
    private Map<String, Object> listedByCli(Vendor vendor, String client) throws Exception {
        VendorSettingsService.CliCatalogResult metadata;
        try {
            metadata = cliMetadata.query(client, vendor.profiles().get(0).command(), project, cliHome);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("catalog refresh cancelled");
            }
            LOG.debug("CLI metadata query failed for " + vendor.id(), unavailable);
            Map<String, Object> failed = new LinkedHashMap<>(unavailable("catalog_cli_metadata_failed"));
            if (unavailable instanceof CliModelCatalog.ProtocolFailure failure) failed.put("refresh_failure_code", failure.code());
            return failed;
        }
        if (metadata == null) return unavailable("catalog_not_supported");
        List<Map<String, Object>> models = new ArrayList<>();
        for (Map<String, Object> item : metadata.models()) {
            String id = safe(item.get("id"));
            if (id != null) models.add(model(id, safe(item.get("label")), List.of()));
            if (models.size() >= 2000) break;
        }
        if (models.isEmpty()) return unavailable("catalog_response_invalid");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "available");
        result.put("source", metadata.source());
        result.put("models", models);
        result.put("fetched_at", metadata.fetchedAt() == null ? Instant.now().toString() : metadata.fetchedAt());
        result.put("timestamp_source", "metadata_query");
        result.put("refresh_mode", "cli_metadata");
        result.put("freshness", "unknown");
        result.put("warning", "claude".equals(client)
                ? "Claude Code has no model list; these are the aliases its --help names. A full model name also works."
                : "The installed CLI returned this list. Listing does not prove model access.");
        return result;
    }

    Map<String, Object> loadApiCatalog(Connection connection) throws Exception {
        if (!connection.enabled()) return unavailable("connection_disabled");
        String token = new CredentialResolver(environment).resolve(connection);
        var reply = ApiExecutor.call(connection, "GET", URI.create(connection.baseUrl() + "/models"),
                null, token, Duration.ofSeconds(15));
        if (reply.status() != 200) {
            return unavailable(reply.status() == 401 || reply.status() == 403
                    ? "catalog_auth_failed" : "catalog_http_failed");
        }
        Map<String, Object> data = Json.parseObject(reply.body());
        if (!(data.get("data") instanceof List<?> entries)) {
            return unavailable("catalog_response_invalid");
        }
        Map<String, Map<String, Object>> models = new LinkedHashMap<>();
        for (Object entry : entries) {
            if (models.size() >= 2000) break;
            if (entry instanceof Map<?, ?> value) {
                String id = safe(value.get("id"));
                String label = safe(value.get("name"));
                if (id != null && (token == null || !id.contains(token))
                        && (label == null || token == null || !label.contains(token))) {
                    models.put(id, apiModel(connection, id, label, value));
                }
            }
        }
        if (models.isEmpty()) return unavailable("catalog_empty");
        return Map.of(
                "status", "available",
                "source", "provider_models_endpoint",
                "fetched_at", Instant.now().toString(),
                "timestamp_source", "provider_endpoint",
                "refresh_mode", "remote_metadata",
                "models", new ArrayList<>(models.values()),
                "warning", "Catalog membership does not prove key access or coding capability.");
    }

    static Map<String, Object> apiModel(Connection connection, String id, String label, Map<?, ?> value) {
        Map<String, Object> row = new LinkedHashMap<>(model(id, label, List.of()));
        if (!Set.of("openrouter", "custom").contains(connection.provider())
                || !(value.get("reasoning") instanceof Map<?, ?> reasoning)
                || !reasoning.containsKey("supported_efforts")) {
            return row;
        }
        Object declared = reasoning.get("supported_efforts");
        List<String> levels = new ArrayList<>();
        if (declared == null) {
            levels.addAll(EffortCapabilities.API_LEVELS);
        } else if (declared instanceof List<?> list) {
            for (Object level : list) {
                if (level instanceof String text && EffortCapabilities.API_LEVELS.contains(text)) {
                    levels.add(text);
                }
            }
        }
        if (Boolean.TRUE.equals(reasoning.get("mandatory"))) {
            levels.removeIf("none"::equals);
        }
        row.put("efforts", EffortCapabilities.ordered(levels));
        row.put("effort_delivery", "openrouter_reasoning");
        return row;
    }

    static VendorSettingsService.CatalogEfforts catalogEfforts(Path home, UserConfig user, Profile profile) {
        String id = VendorSettingsService.displayVendorId(profile);
        if (VendorSettingsService.UNMAPPED.equals(id)) return null;
        String configuration = VendorSettingsService.catalogConfiguration(user, profile);
        if (configuration == null) return null;
        Map<String, Object> catalog = withFreshness(readCache(home.resolve("vendors").resolve(id + "-catalog.json")));
        if (!"available".equals(catalog.get("status"))
                || Boolean.TRUE.equals(catalog.get("stale"))
                || (profile.connectionRef() != null && !"current".equals(catalog.get("freshness")))
                || !Objects.equals(catalog.get("configuration"), configuration)
                || !(catalog.get("models") instanceof List<?> models)) {
            return null;
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        Map<String, String> deliveries = new LinkedHashMap<>();
        for (Object value : models) {
            if (value instanceof Map<?, ?> model
                    && model.get("id") instanceof String modelId
                    && model.get("efforts") instanceof List<?> efforts) {
                result.put(modelId, efforts.stream().filter(String.class::isInstance).map(String.class::cast).toList());
                if ("openrouter_reasoning".equals(model.get("effort_delivery"))) {
                    deliveries.put(modelId, "openrouter_reasoning");
                }
            }
        }
        return new VendorSettingsService.CatalogEfforts(
                Map.copyOf(result), Map.copyOf(deliveries), safe(catalog.get("source")), safe(catalog.get("fetched_at")));
    }

    static Map<String, Object> withFreshness(Map<String, Object> catalog) {
        Map<String, Object> result = new LinkedHashMap<>(catalog);
        String freshness = "unknown";
        if (Boolean.TRUE.equals(catalog.get("stale"))) {
            freshness = "stale";
        } else if (catalog.get("fetched_at") != null) {
            try {
                Duration age = Duration.between(Instant.parse(String.valueOf(catalog.get("fetched_at"))), Instant.now());
                if (!age.isNegative()) {
                    freshness = age.compareTo(Duration.ofHours(24)) > 0 ? "stale"
                            : "metadata_query".equals(catalog.get("timestamp_source")) ? "unknown" : "current";
                }
            } catch (Exception unparseable) {
                LOG.debug("Ignoring unparseable catalog fetched_at timestamp", unparseable);
            }
        }
        result.put("freshness", freshness);
        result.put("stale", "stale".equals(freshness));
        if ("stale".equals(freshness) && !result.containsKey("code")) {
            result.put("code", "catalog_stale");
        }
        return result;
    }

    static Map<String, Object> catalogView(Map<String, Object> catalog, Vendor vendor) {
        Map<String, Object> result = new LinkedHashMap<>(withFreshness(catalog));
        String client = vendor.profiles().isEmpty() ? "" : ServiceBinding.client(vendor.profiles().get(0).command());
        if ("agy".equals(client) && result.get("models") instanceof List<?> listed) {
            // A cache written before the filter still holds Claude rows; never offer them here.
            result.put("models", listed.stream().filter(row -> !(row instanceof Map<?, ?> model
                    && CliModelCatalog.anthropicModel(String.valueOf(model.get("id")), String.valueOf(model.get("label"))))).toList());
        }
        if (!result.containsKey("refresh_mode")) {
            result.put("refresh_mode", vendor.connection() != null ? "remote_metadata" : "local_cache");
        }
        String instruction;
        if (vendor.connection() != null) {
            instruction = "Request GET /models. This checks catalog membership only; model access and role admission remain separate.";
        } else if ("codex".equals(client)) {
            instruction = "Query the installed Codex CLI with app-server model/list. The response may use the CLI cache; "
                    + "no upstream force-refresh is promised. If unavailable, update the CLI and reopen its model menu, then reread the cache.";
        } else if ("grok".equals(client)) {
            instruction = "Run grok models to request model metadata and update the CLI cache. "
                    + "If unavailable, update/authenticate Grok CLI and reread its local cache.";
        } else {
            instruction = "This CLI has no verified metadata refresh operation here. "
                    + "Use its current model documentation and enter the model manually.";
        }
        result.put("refresh_instruction", instruction);
        return result;
    }

    static Map<String, Object> unavailable(String code) {
        return Map.of(
                "status", "unavailable",
                "code", code,
                "models", List.of(),
                "warning", "Could not load a current model list. Enter a model from the vendor's current documentation.");
    }

    static Map<String, Object> readCache(Path path) {
        try {
            if (Files.isRegularFile(path) && Files.size(path) <= MAX_CACHE_BYTES) {
                return Json.parseObject(Files.readString(path));
            }
        } catch (Exception unreadable) {
            LOG.debug("Ignoring unreadable vendor cache file " + path, unreadable);
        }
        return Map.of();
    }

    static String configuration(Vendor vendor) {
        return vendor.connection() != null ? vendor.connection().fingerprint()
                : hash(vendor.profiles().stream().map(VendorSettingsService::vendorId)
                        .distinct().sorted().toList().toString());
    }

    static Set<String> ids(Object value) {
        Set<String> result = new LinkedHashSet<>();
        if (value instanceof List<?> values) {
            for (Object item : values) {
                String id = safe(item);
                if (id != null) result.add(id);
            }
        }
        return result;
    }

    static Set<String> modelIds(Object value) {
        Set<String> result = new LinkedHashSet<>();
        if (value instanceof List<?> models) {
            for (Object item : models) {
                if (item instanceof Map<?, ?> row) {
                    String id = safe(row.get("id"));
                    if (id != null) result.add(id);
                }
            }
        }
        return result;
    }

    static String safe(Object value) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 256
                || text.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return text;
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String providerLabel(String provider) {
        if (provider == null) return "";
        return switch (provider) {
            case "openai" -> "OpenAI";
            case "x-ai" -> "xAI";
            case "deepseek" -> "DeepSeek";
            case "antigravity" -> "Google Antigravity";
            case "google" -> "Google (Gemini CLI)";
            case "anthropic" -> "Anthropic";
            case "openrouter" -> "OpenRouter";
            case "gonkarouter" -> "GonkaRouter";
            case "joingonka" -> "JoinGonka";
            default -> provider;
        };
    }

    static String docs(String provider) {
        if (provider == null) return "";
        return switch (provider) {
            case "openai" -> "https://developers.openai.com/codex/models";
            case "x-ai" -> "https://docs.x.ai/developers/models";
            case "google", "antigravity" -> "https://antigravity.google/docs/models/";
            case "anthropic" -> "https://platform.claude.com/docs/en/about-claude/models/overview";
            case "openrouter" -> "https://openrouter.ai/models";
            case "gonkarouter" -> "https://gonkarouter.io/";
            case "joingonka" -> "https://gate.joingonka.ai/dashboard";
            case "deepseek" -> "https://api-docs.deepseek.com/quick_start/pricing";
            default -> "";
        };
    }

    private static Map<String, Object> model(String id, String label, List<String> efforts) {
        return Map.of(
                "id", id,
                "label", label == null ? id : label,
                "efforts", EffortCapabilities.ordered(efforts),
                "origin", "catalog");
    }

    private static List<String> efforts(Object value, String key) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> row) {
                    String effort = safe(row.get(key));
                    if (effort != null && effort.matches("[a-z][a-z0-9_-]{0,31}")) {
                        result.add(effort);
                    }
                }
            }
        }
        return result;
    }
}
