package dev.oseer.config;

import java.util.Locale;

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

    /** Known developer of the profile's saved vendor, or null when that vendor proves none. */
    public static String ofProfile(Profile profile) {
        if (profile == null || profile.modelVendor() == null) return null;
        return known(profile.modelVendor());
    }

    /**
     * Why this per-run model must not replace the profile's model, or null when it may.
     *
     * A reader ({@code read_only}) is refused unless both developers are proven and they
     * match: an unknown vendor or an unknown id would otherwise be labelled independent.
     * A writer is refused only when both are proven and they differ. An unknown writer
     * model does not invent a conflict.
     */
    public static String overrideProblem(Profile profile, String model) {
        if (profile == null || model == null) return null;
        String modelDeveloper = of(model);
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
        return null;
    }

    /**
     * A developer this check knows how to compare. An unknown qualifier stays null so a
     * caller cannot invent a conflict or hide one by reading the leaf.
     */
    public static String known(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String id = raw.trim().toLowerCase(Locale.ROOT);
        if ("antigravity".equals(id) || "agy".equals(id)) return "google";
        if ("zhipu".equals(id)) return "z-ai";
        if ("llama".equals(id)) return "meta-llama";
        if ("mistral".equals(id)) return "mistralai";
        String canonical = Profile.canonicalVendor(id);
        if (canonical == null) return null;
        canonical = canonical.toLowerCase(Locale.ROOT);
        if ("zhipu".equals(canonical)) return "z-ai";
        if ("llama".equals(canonical)) return "meta-llama";
        if ("mistral".equals(canonical)) return "mistralai";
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

    /** Unqualified leaf. Open weights ({@code gpt-oss}) are not OpenAI. */
    private static String developerOfLeaf(String id) {
        if (id.startsWith("gpt-oss")) return null;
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

    /** Claude names that are real model ids, not provider aliases with a family prefix. */
    private static boolean claudeFamily(String id) {
        if (id.equals("claude") || id.equals("opus") || id.equals("sonnet") || id.equals("haiku")) return true;
        if (id.startsWith("claude-") && id.length() > "claude-".length()
                && Character.isDigit(id.charAt("claude-".length()))) {
            return true;
        }
        for (String name : new String[] {"opus", "sonnet", "haiku"}) {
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
