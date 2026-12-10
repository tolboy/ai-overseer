package dev.oseer.config;

import dev.oseer.json.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
        if (profile == null || user == null || user.home() == null || model == null || model.isBlank()) {
            return false;
        }
        if (model.contains("/")) return false;
        if (!profile.verified() || !"anthropic".equals(ofProfile(profile))) return false;
        if (profile.connectionRef() != null || profile.harness() != null) return false;
        if (!"direct".equals(profile.runner()) && !"orca".equals(profile.runner())) return false;
        Path cache = user.home().resolve("vendors").resolve("cli-provider-anthropic-catalog.json");
        if (!Files.isRegularFile(cache)) return false;
        try {
            Map<String, Object> catalog = Json.parseObject(Files.readString(cache));
            if (!"available".equals(catalog.get("status"))) return false;
            if (!(catalog.get("models") instanceof List<?> models)) return false;
            for (Object entry : models) {
                if (entry instanceof Map<?, ?> row && model.equals(row.get("id"))) return true;
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    /**
     * Record the developer of a writer or planner attempt on the attempt row.
     *
     * A generic channel (local, ollama, openrouter, custom, unknown, or blank) cannot prove
     * which developer actually ran behind a wrapper or alias: provenance stays unproven
     * ({@code developer_unproven: true}) even when the saved model equals the dispatched model,
     * while any recognized model developer is still recorded on {@code vendor} so a reviewer
     * from that developer is refused as same-vendor. On a trusted non-generic channel, an
     * unchanged model keeps the saved vendor; a proven override records its developer, and an
     * unproven override drops the vendor and marks the attempt unproven.
     */
    public static void applyWriterDeveloper(Map<String, Object> attempt, String savedModel,
                                            String dispatchedModel, String savedVendor) {
        if (attempt == null) return;
        String effectiveModel = (dispatchedModel != null && !dispatchedModel.isBlank())
                ? dispatchedModel : savedModel;
        String reportedModel = attempt.get("model_reported") instanceof String r && !r.isBlank() ? r : null;
        if (isUnprovenDeveloper(savedVendor)) {
            String developer = of(effectiveModel);
            if (developer == null && reportedModel != null) developer = of(reportedModel);
            if (developer != null) {
                attempt.put("vendor", developer);
            } else {
                attempt.remove("vendor");
            }
            attempt.put("developer_unproven", true);
            return;
        }
        boolean override = dispatchedModel != null && !dispatchedModel.equals(savedModel);
        if (!override) return;
        String developer = of(dispatchedModel);
        if (developer != null) {
            attempt.put("vendor", developer);
            attempt.remove("developer_unproven");
        } else {
            attempt.remove("vendor");
            attempt.put("developer_unproven", true);
        }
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
