package dev.oseer.config;

import dev.oseer.json.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One developer resolver for a saved profile and for a per-run model override.
 *
 * Independence is about who built the model that will actually run. A router prefix
 * ({@code openrouter/}, {@code proxy/}, {@code models/}) is not a developer, so it falls
 * through. An unknown namespace does not fall through to the leaf: guessing would credit
 * a reviewer with a developer the id never proved. A leaf counts only when it is a
 * well-formed family id ({@code claude-3-5-sonnet}, {@code sonnet-4}, {@code minimax-m2}),
 * not an arbitrary alias such as {@code sonnet-fast}.
 */
public final class ModelDeveloper {
    private ModelDeveloper() {}

    /** Known developer of a model id, or null when the id does not prove one. */
    public static String of(String model) {
        if (model == null || model.isBlank()) return null;
        String[] parts = model.trim().split("/");
        int index = 0;
        while (index < parts.length - 1 && router(parts[index])) index++;
        if (index < parts.length - 1) {
            // A remaining qualifier is a namespace. Use it only when it names a developer.
            return known(parts[index]);
        }
        return developerOfLeaf(parts[parts.length - 1].toLowerCase(Locale.ROOT));
    }

    /**
     * Known developer of {@code model} on {@code profile}, consulting verified native Claude CLI
     * catalog metadata when an unqualified alias is advertised by the installed CLI. Multi-developer
     * channels (API, OpenCode, generic/local) never use this fallback.
     */
    public static String of(Profile profile, String model, UserConfig user) {
        String resolved = of(model);
        if (resolved != null) return resolved;
        if (nativeClaudeCatalogAlias(profile, model, user)) return "anthropic";
        return null;
    }

    /** Known developer of the profile's saved vendor, or null when that vendor proves none. */
    public static String ofProfile(Profile profile) {
        if (profile == null || profile.modelVendor() == null) return null;
        return known(profile.modelVendor());
    }

    public static String overrideProblem(Profile profile, String model) {
        return overrideProblem(profile, model, null);
    }

    /**
     * Why this per-run model must not replace the profile's model, or null when it may.
     *
     * A reader ({@code read_only}) is refused unless both developers are proven and they
     * match: an unknown vendor or an unknown id would otherwise be labelled independent.
     * A writer is refused when both are proven and they differ, and also when the profile
     * vendor is generic (local, ollama, openrouter, custom) and the override does not prove
     * a developer. A proven override on that generic profile is allowed and recorded as the
     * model developer, not as the generic vendor.
     */
    public static String overrideProblem(Profile profile, String model, UserConfig user) {
        if (profile == null || model == null) return null;
        String modelDeveloper = of(profile, model, user);
        String profileDeveloper = ofProfile(profile);
        if (modelDeveloper != null && profileDeveloper != null && !modelDeveloper.equals(profileDeveloper)) {
            return "model " + model + " is developed by " + modelDeveloper
                    + " but profile " + profile.name() + " belongs to " + profileDeveloper
                    + ", so a per-run model would change the model developer";
        }
        if (profile.readOnly() && (modelDeveloper == null || profileDeveloper == null)) {
            return "the model developer cannot be proven for " + model
                    + " on profile " + profile.name()
                    + ", so a reviewer override is refused";
        }
        if (!profile.readOnly() && genericVendor(profile.modelVendor()) && modelDeveloper == null) {
            return "the model developer cannot be proven for " + model
                    + " on profile " + profile.name()
                    + ", so a writer override on a generic vendor is refused";
        }
        return null;
    }

    private static boolean nativeClaudeCatalogAlias(Profile profile, String model, UserConfig user) {
        return claudeCatalogEntry(profile, model, user) != null;
    }

    private static Map<?, ?> claudeCatalogEntry(Profile profile, String model, UserConfig user) {
        if (profile == null || user == null || user.home() == null || model == null || model.isBlank()) {
            return null;
        }
        if (model.contains("/")) return null;
        if (!profile.verified() || !"anthropic".equals(ofProfile(profile))) return null;
        if (profile.connectionRef() != null || profile.harness() != null) return null;
        if (!"direct".equals(profile.runner()) && !"orca".equals(profile.runner())) return null;
        Path cache = user.home().resolve("vendors").resolve("cli-provider-anthropic-catalog.json");
        if (!Files.isRegularFile(cache)) return null;
        try {
            Map<String, Object> catalog = Json.parseObject(Files.readString(cache));
            if (!"available".equals(catalog.get("status"))) return null;
            if (!(catalog.get("models") instanceof List<?> models)) return null;
            for (Object entry : models) {
                if (entry instanceof Map<?, ?> row && row.get("id") instanceof String id
                        && id.equalsIgnoreCase(model.trim())) {
                    return row;
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    /**
     * Resolves a native alias to a concrete model id when catalog metadata supplies one,
     * otherwise returns the original model string unchanged.
     */
    public static String resolveAlias(Profile profile, String model, UserConfig user) {
        if (model == null || model.isBlank()) return model;
        Map<?, ?> entry = claudeCatalogEntry(profile, model, user);
        if (entry != null) {
            for (String key : List.of("resolved_model", "target_model", "concrete_id", "model")) {
                if (entry.get(key) instanceof String target && !target.isBlank()
                        && !target.trim().equalsIgnoreCase(model.trim())) {
                    return target.trim();
                }
            }
        }
        return model.trim();
    }

    /**
     * Whether two model identifiers refer to the same underlying model for same-vendor peer
     * independence: exact normalized match, catalog-resolved alias match, an unversioned
     * native alias covering a concrete model of the same family (e.g. {@code opus} vs
     * {@code claude-opus-4-6}), or a dated snapshot of the same concrete version.
     */
    public static boolean samePeerModel(String first, String second) {
        return samePeerModel(first, second, null, null);
    }

    public static boolean samePeerModel(String first, String second, Profile profile, UserConfig user) {
        String a = normalizedModel(resolveAlias(profile, first, user));
        String b = normalizedModel(resolveAlias(profile, second, user));
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        return aliasCoversConcrete(a, b) || aliasCoversConcrete(b, a);
    }

    private static boolean aliasCoversConcrete(String alias, String concrete) {
        if (alias.equals("claude")) return claudeFamily(concrete);
        for (String tier : new String[] {"opus", "sonnet", "haiku", "fable"}) {
            if (alias.equals(tier) || alias.equals("claude-" + tier)) {
                if (concrete.equals(tier) || concrete.equals("claude-" + tier)
                        || concrete.startsWith("claude-" + tier + "-")
                        || concrete.startsWith(tier + "-")) {
                    return true;
                }
            }
        }
        for (String family : new String[] {"codex", "gemini-pro", "gemini-flash"}) {
            if (alias.equals(family) && concrete.startsWith(family + "-")) {
                return true;
            }
        }
        // Dated snapshot of the exact same version (e.g. claude-opus-4-6 vs claude-opus-4-6-20260205
        // or gpt-5 vs gpt-5-2025-08-07).
        if (concrete.startsWith(alias + "-")) {
            String suffix = concrete.substring(alias.length() + 1);
            if (suffix.matches("\\d{8}|\\d{4}-\\d{2}-\\d{2}")) return true;
        }
        return false;
    }

    /**
     * Record the developer of a writer or planner attempt on the attempt row.
     *
     * A generic channel (local, ollama, openrouter, custom, unknown, or blank) cannot prove
     * which developer actually ran behind a wrapper or alias: provenance stays unproven
     * ({@code developer_unproven: true}) even when the saved model equals the dispatched model,
     * while any recognized model developer is still recorded so a reviewer from that developer
     * is refused as same-vendor.
     *
     * On a non-generic channel, served-model evidence ({@code model_reported}) and requested
     * model identity are checked against the saved vendor. If {@code model_reported} or the
     * effective model maps to a different developer than the saved vendor, all implicated
     * developers are recorded in {@code overlapping_vendors} and provenance is marked unproven
     * ({@code developer_unproven: true}) so no reviewer receives {@code independent} credit.
     */
    public static void applyWriterDeveloper(Map<String, Object> attempt, String savedModel,
                                            String dispatchedModel, String savedVendor) {
        applyWriterDeveloper(attempt, null, savedModel, dispatchedModel, savedVendor, null);
    }

    public static void applyWriterDeveloper(Map<String, Object> attempt, Profile profile,
                                            String savedModel, String dispatchedModel,
                                            String savedVendor, UserConfig user) {
        if (attempt == null) return;
        String effectiveModel = (dispatchedModel != null && !dispatchedModel.isBlank())
                ? dispatchedModel : savedModel;
        String reportedModel = attempt.get("model_reported") instanceof String r && !r.isBlank() ? r : null;
        String effectiveDev = of(profile, effectiveModel, user);
        String reportedDev = of(profile, reportedModel, user);
        String savedCanonical = savedVendor == null || savedVendor.isBlank()
                ? null : Profile.canonicalVendor(savedVendor);

        Set<String> implicated = new LinkedHashSet<>();
        if (savedCanonical != null && !isUnprovenDeveloper(savedCanonical)) implicated.add(savedCanonical);
        if (effectiveDev != null && !isUnprovenDeveloper(effectiveDev)) implicated.add(effectiveDev);
        if (reportedDev != null && !isUnprovenDeveloper(reportedDev)) implicated.add(reportedDev);

        if (isUnprovenDeveloper(savedCanonical)) {
            if (reportedDev != null) attempt.put("vendor", reportedDev);
            else if (effectiveDev != null) attempt.put("vendor", effectiveDev);
            else attempt.remove("vendor");
            if (implicated.size() > 1) attempt.put("overlapping_vendors", List.copyOf(implicated));
            attempt.put("developer_unproven", true);
            return;
        }
        boolean override = dispatchedModel != null && !dispatchedModel.equals(savedModel);
        if (override) {
            if (effectiveDev == null) {
                if (reportedDev != null) attempt.put("vendor", reportedDev);
                else attempt.remove("vendor");
                if (!implicated.isEmpty()) attempt.put("overlapping_vendors", List.copyOf(implicated));
                attempt.put("developer_unproven", true);
                return;
            }
            boolean conflict = (reportedDev != null && !reportedDev.equals(effectiveDev))
                    || (known(savedCanonical) != null && !effectiveDev.equals(savedCanonical));
            if (conflict) {
                attempt.put("vendor", reportedDev != null ? reportedDev : effectiveDev);
                attempt.put("overlapping_vendors", List.copyOf(implicated));
                attempt.put("developer_unproven", true);
                return;
            }
            attempt.put("vendor", effectiveDev);
            attempt.remove("overlapping_vendors");
            attempt.remove("developer_unproven");
            return;
        }
        boolean conflict = (reportedDev != null && !reportedDev.equals(savedCanonical))
                || (effectiveDev != null && !effectiveDev.equals(savedCanonical));
        if (conflict) {
            attempt.put("vendor", reportedDev != null ? reportedDev : effectiveDev);
            attempt.put("overlapping_vendors", List.copyOf(implicated));
            attempt.put("developer_unproven", true);
            return;
        }
        attempt.put("vendor", savedCanonical);
    }

    /** A profile vendor that does not itself prove who built the model. */
    public static boolean genericVendor(String vendor) {
        if (vendor == null || vendor.isBlank()) return false;
        String id = vendor.trim().toLowerCase(Locale.ROOT);
        return switch (id) {
            case "local", "ollama", "openrouter", "custom", "unknown" -> true;
            default -> false;
        };
    }

    /** True when the vendor is missing, blank, or a generic/wrapper label that proves no developer. */
    public static boolean isUnprovenDeveloper(String vendor) {
        return vendor == null || vendor.isBlank() || genericVendor(vendor);
    }

    /** Normalized model identifier for same-model peer comparisons (strips router and developer prefixes). */
    public static String normalizedModel(String model) {
        if (model == null || model.isBlank()) return null;
        String trimmed = model.trim().toLowerCase(Locale.ROOT);
        String[] parts = trimmed.split("/");
        int index = 0;
        while (index < parts.length - 1 && (router(parts[index]) || known(parts[index]) != null)) {
            index++;
        }
        if (index == 0) return trimmed;
        return String.join("/", java.util.Arrays.copyOfRange(parts, index, parts.length));
    }

    /**
     * A developer this check knows how to compare. An unknown qualifier stays null so a
     * caller cannot invent a conflict or hide one by reading the leaf.
     */
    public static String known(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String canonical = Profile.canonicalVendor(raw.trim().toLowerCase(Locale.ROOT));
        if (canonical == null) return null;
        canonical = canonical.toLowerCase(Locale.ROOT);
        return switch (canonical) {
            case "openai", "anthropic", "x-ai", "google", "deepseek", "z-ai",
                    "minimax", "qwen", "meta-llama", "mistralai" -> canonical;
            default -> null;
        };
    }

    private static boolean router(String segment) {
        if (segment == null) return false;
        String id = segment.trim().toLowerCase(Locale.ROOT);
        return "openrouter".equals(id) || "proxy".equals(id) || "models".equals(id);
    }

    /**
     * Product ids that do not carry a version digit but are still a first-party model.
     * Unknown namespaces stay null so a reviewer cannot be credited with a guessed developer.
     */
    private static String firstPartyProduct(String id) {
        if (id.startsWith("grok-code-fast")) return "x-ai";
        if (id.equals("deepseek-chat") || id.equals("deepseek-reasoner") || id.equals("deepseek-coder")
                || id.startsWith("deepseek-chat-") || id.startsWith("deepseek-reasoner-")
                || id.startsWith("deepseek-coder-")) {
            return "deepseek";
        }
        if (id.equals("gemini-pro") || id.equals("gemini-flash")
                || id.startsWith("gemini-pro-") || id.startsWith("gemini-flash-")
                || id.startsWith("gemini-exp-")) {
            return "google";
        }
        if (id.equals("codex-mini") || id.startsWith("codex-mini-")) return "openai";
        if (id.equals("qwen-plus") || id.equals("qwen-max") || id.equals("qwen-turbo") || id.equals("qwen-coder")
                || id.startsWith("qwen-plus-") || id.startsWith("qwen-max-")
                || id.startsWith("qwen-turbo-") || id.startsWith("qwen-coder-")) {
            return "qwen";
        }
        if (id.equals("glm") || id.startsWith("glm-")) return "z-ai";
        if (id.equals("minimax") || id.startsWith("minimax-")) return "minimax";
        return null;
    }

    /** Unqualified leaf. Open weights ({@code gpt-oss}) are not OpenAI. */
    private static String developerOfLeaf(String id) {
        if (id.startsWith("gpt-oss")) return null;
        String product = firstPartyProduct(id);
        if (product != null) return product;
        if (claudeFamily(id)) return "anthropic";
        if (versioned(id, "gpt") || id.matches("o\\d.*")) return "openai";
        if (versioned(id, "gemini")) return "google";
        if (versioned(id, "grok")) return "x-ai";
        if (versioned(id, "deepseek")) return "deepseek";
        if (versioned(id, "glm")) return "z-ai";
        if (versioned(id, "qwen")) return "qwen";
        if (versioned(id, "llama")) return "meta-llama";
        if (mistralFamily(id)) return "mistralai";
        if (versioned(id, "minimax")) return "minimax";
        if (id.equals("codex") || id.equals("codex-mini") || versioned(id, "codex")) return "openai";
        return null;
    }

    /**
     * Exact family, a digit glued on ({@code qwen2.5}), {@code family-}\u003cdigit\u003e
     * ({@code sonnet-4}), or a one-letter size token ({@code minimax-m2}, {@code deepseek-v3}).
     * {@code sonnet-fast} is none of those.
     */
    private static boolean versioned(String id, String family) {
        if (id.equals(family)) return true;
        if (id.startsWith(family) && id.length() > family.length()
                && Character.isDigit(id.charAt(family.length()))) {
            return true;
        }
        String dashed = family + "-";
        if (!id.startsWith(dashed) || id.length() == dashed.length()) return false;
        char next = id.charAt(dashed.length());
        if (Character.isDigit(next)) return true;
        return Character.isLetter(next) && id.length() > dashed.length() + 1
                && Character.isDigit(id.charAt(dashed.length() + 1));
    }

    /** Claude names that are real model ids or native Claude CLI aliases, not arbitrary provider aliases. */
    private static boolean claudeFamily(String id) {
        if (id.equals("claude") || id.equals("opus") || id.equals("sonnet")
                || id.equals("haiku") || id.equals("fable")) return true;
        if (id.startsWith("claude-") && id.length() > "claude-".length()
                && Character.isDigit(id.charAt("claude-".length()))) {
            return true;
        }
        for (String name : new String[] {"opus", "sonnet", "haiku", "fable"}) {
            String compound = "claude-" + name;
            if (id.equals(compound)) return true;
            String versioned = compound + "-";
            if (id.startsWith(versioned) && id.length() > versioned.length()
                    && Character.isDigit(id.charAt(versioned.length()))) {
                return true;
            }
            if (versioned(id, name)) return true;
        }
        return false;
    }

    private static boolean mistralFamily(String id) {
        if (versioned(id, "mistral")) return true;
        for (String size : new String[] {"large", "small", "medium", "mini", "tiny", "nano"}) {
            String named = "mistral-" + size;
            if (id.equals(named) || id.startsWith(named + "-")) return true;
        }
        return false;
    }
}
