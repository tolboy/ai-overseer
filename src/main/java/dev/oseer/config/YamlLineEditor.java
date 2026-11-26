package dev.oseer.config;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Comment-preserving line-level YAML editing primitives for {@link RosterCommand},
 * allowing targeted updates to {@code policy.yaml} and {@code profiles/*.yaml}
 * without round-tripping and stripping operator comments.
 */
final class YamlLineEditor {

    private YamlLineEditor() {}

    static String applySet(List<String> lines, String role, List<String> names,
                           String strategy, List<String> before, List<String> after) {
        int rolesLine = findKey(lines, 0, lines.size(), "roles", 0, Integer.MAX_VALUE);
        if (rolesLine < 0) return "policy_line_not_found: no roles: block";
        int rolesIndent = indent(lines.get(rolesLine));
        int rolesEnd = blockEnd(lines, rolesLine, rolesIndent);

        int roleLine = findKey(lines, rolesLine + 1, rolesEnd, role, rolesIndent + 1, Integer.MAX_VALUE);
        if (roleLine < 0) {
            int childIndent = existingChildIndent(lines, rolesLine, rolesEnd, rolesIndent + 2);
            int roleIndent = Math.max(rolesIndent + 2, childIndent - 2);
            if (roleIndent < rolesIndent + 2) roleIndent = rolesIndent + 2;
            String pad = indentOf(roleIndent);
            String nested = indentOf(roleIndent + 2);
            boolean independent = "reviewer".equals(role) || "visual_qa".equals(role);
            List<String> block = new ArrayList<>();
            block.add(pad + role + ":");
            block.add(nested + "profiles: " + flowList(names));
            block.add(nested + "strategy: " + (strategy == null ? "first" : strategy));
            block.add(nested + "require_independent_vendor: " + independent);
            int insertAt = lastNonBlankBefore(lines, rolesEnd, rolesLine);
            lines.addAll(insertAt, block);
            before.addAll(List.of());
            after.addAll(block);
            return null;
        }

        int roleIndent = indent(lines.get(roleLine));
        int roleEnd = blockEnd(lines, roleLine, roleIndent);
        int profilesLine = findKey(lines, roleLine + 1, roleEnd, "profiles", roleIndent + 1, Integer.MAX_VALUE);
        if (profilesLine < 0) return "policy_line_not_found: no profiles: line under roles." + role;
        int profilesEnd = profilesSpanEnd(lines, profilesLine, roleEnd);
        List<String> replaced = new ArrayList<>(lines.subList(profilesLine, profilesEnd));
        before.addAll(replaced);
        String profilesIndent = indentOf(indent(lines.get(profilesLine)));
        String newProfiles = profilesIndent + "profiles: " + flowList(names);
        replaceRange(lines, profilesLine, profilesEnd, List.of(newProfiles));
        after.add(newProfiles);
        roleEnd += 1 - replaced.size();

        if (strategy != null) {
            int strategyLine = findKey(lines, roleLine + 1, roleEnd, "strategy", roleIndent + 1, Integer.MAX_VALUE);
            String newStrategy = profilesIndent + "strategy: " + strategy;
            if (strategyLine < 0) {
                lines.add(profilesLine + 1, newStrategy);
                after.add(newStrategy);
            } else {
                before.add(lines.get(strategyLine));
                lines.set(strategyLine, newStrategy);
                after.add(newStrategy);
            }
        }
        return null;
    }

    static String applyModel(List<String> lines, String model, String effort,
                             boolean keepVerified, List<String> before, List<String> after) {
        int modelLine = findKey(lines, 0, lines.size(), "model", 0, Integer.MAX_VALUE);
        String newModel = (modelLine >= 0 ? indentOf(indent(lines.get(modelLine))) : "")
                + "model: " + yamlScalar(model);
        if (modelLine < 0) {
            int vendorLine = findKey(lines, 0, lines.size(), "vendor", 0, Integer.MAX_VALUE);
            int insertAt = vendorLine >= 0 ? vendorLine + 1 : 1;
            String pad = vendorLine >= 0 ? indentOf(indent(lines.get(vendorLine))) : "";
            newModel = pad + "model: " + yamlScalar(model);
            lines.add(insertAt, newModel);
            after.add(newModel);
            modelLine = insertAt;
        } else {
            before.add(lines.get(modelLine));
            lines.set(modelLine, newModel);
            after.add(newModel);
        }

        if (effort != null) {
            int effortLine = findKey(lines, 0, lines.size(), "effort", 0, Integer.MAX_VALUE);
            String pad = indentOf(indent(lines.get(modelLine)));
            String newEffort = pad + "effort: " + yamlScalar(effort);
            if (effortLine < 0) {
                lines.add(modelLine + 1, newEffort);
                after.add(newEffort);
            } else {
                before.add(lines.get(effortLine));
                lines.set(effortLine, newEffort);
                after.add(newEffort);
            }
        }

        if (!keepVerified) unverify(lines, before, after);
        return null;
    }

    static void forwardModel(List<String> lines, String oldModel, List<String> before, List<String> after) {
        int base = documentIndent(lines);
        String old = Pattern.quote(oldModel);
        int argsLine = findKey(lines, 0, lines.size(), "args", base, base);
        if (argsLine >= 0) {
            String header = lines.get(argsLine);
            if (stripComment(header).contains("[")) {
                replaceLine(lines, argsLine, header.replaceAll("(?<=[\\[,])(\\s*)([\"']?)" + old
                        + "\\2(\\s*)(?=[,\\]])", "$1\"{{model}}\"$3"), before, after);
            } else {
                int end = blockEnd(lines, argsLine, indent(header));
                for (int i = argsLine + 1; i < end; i++) {
                    String line = lines.get(i);
                    replaceLine(lines, i, line.replaceFirst("^(\\s*-\\s*)([\"']?)" + old
                            + "\\2(?=\\s*(#.*)?$)", "$1\"{{model}}\""), before, after);
                }
            }
        }
        int verification = findKey(lines, 0, lines.size(), "verification", base, base);
        if (verification < 0) return;
        int end = blockEnd(lines, verification, base);
        int probe = findKey(lines, verification + 1, end, "probe", base + 1, Integer.MAX_VALUE);
        if (probe < 0) return;
        String line = lines.get(probe);
        replaceLine(lines, probe, line.replaceAll("(--model[ =]|-m )" + old + "(?=[\\s'\"]|$)",
                "$1{{model}}"), before, after);
    }

    static void unverify(List<String> lines, List<String> before, List<String> after) {
        int base = documentIndent(lines);
        int key = findKey(lines, 0, lines.size(), "verification", base, base);
        if (key < 0) return;
        String line = lines.get(key);
        String content = stripComment(line);
        String value = content.substring(content.indexOf(':') + 1).strip();
        if (value.startsWith("{")) {
            int open = content.indexOf('{');
            int close = content.lastIndexOf('}');
            if (close <= open) return;
            List<String> kept = new ArrayList<>();
            for (String entry : flowEntries(content.substring(open + 1, close))) {
                if (!"verified_on".equals(flowKey(entry))) kept.add(entry.strip());
            }
            String inner = kept.isEmpty() ? "{}" : "{ " + String.join(", ", kept) + " }";
            replaceLine(lines, key, content.substring(0, open) + inner
                    + content.substring(close + 1) + line.substring(content.length()), before, after);
            return;
        }
        int end = blockEnd(lines, key, base);
        int child = Integer.MAX_VALUE;
        for (int i = key + 1; i < end; i++) {
            if (!isBlankOrComment(lines.get(i))) child = Math.min(child, indent(lines.get(i)));
        }
        for (int i = end - 1; i > key; i--) {
            String candidate = lines.get(i);
            if (indent(candidate) != child || !isKey(candidate, "verified_on")) continue;
            before.add(candidate);
            lines.remove(i);
        }
    }

    static String probeWarning(List<String> lines, boolean hasProbe) {
        if (!hasProbe) {
            return "the profile has no verification.probe, so `oseer profiles --verify` has "
                    + "nothing to run; write one that passes \"{{model}}\" before relying on it";
        }
        int base = documentIndent(lines);
        int verification = findKey(lines, 0, lines.size(), "verification", base, base);
        int end = verification < 0 ? lines.size() : blockEnd(lines, verification, base);
        int probe = verification < 0 ? -1
                : findKey(lines, verification + 1, end, "probe", base + 1, Integer.MAX_VALUE);
        if (probe >= 0 && lines.get(probe).contains("{{model}}")) return null;
        return "verification.probe does not pass {{model}}, so `oseer profiles --verify` would "
                + "call the vendor's default model and stamp this one";
    }

    private static void replaceLine(List<String> lines, int index, String rewritten,
                                    List<String> before, List<String> after) {
        String line = lines.get(index);
        if (rewritten.equals(line)) return;
        before.add(line);
        lines.set(index, rewritten);
        after.add(rewritten);
    }

    private static int documentIndent(List<String> lines) {
        for (String line : lines) {
            if (isBlankOrComment(line) || "---".equals(line.strip())) continue;
            return indent(line);
        }
        return 0;
    }

    private static List<String> flowEntries(String inside) {
        List<String> entries = new ArrayList<>();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        int start = 0;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (inDouble) {
                if (c == '\\') i++;
                else if (c == '"') inDouble = false;
            } else if (inSingle) {
                if (c == '\'') inSingle = false;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                entries.add(inside.substring(start, i));
                start = i + 1;
            }
        }
        String last = inside.substring(start);
        if (!last.isBlank()) entries.add(last);
        return entries;
    }

    private static String flowKey(String entry) {
        String text = entry.strip();
        int colon = text.indexOf(':');
        if (colon < 0) return null;
        String key = text.substring(0, colon).strip();
        if (key.length() >= 2 && (key.startsWith("\"") && key.endsWith("\"")
                || key.startsWith("'") && key.endsWith("'"))) {
            key = key.substring(1, key.length() - 1);
        }
        return key;
    }

    private static String flowList(List<String> names) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) out.append(", ");
            out.append(yamlScalar(names.get(i)));
        }
        return out.append(']').toString();
    }

    private static String yamlScalar(String value) {
        if (value.matches("[A-Za-z0-9_./-]+")) return value;
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static int findKey(List<String> lines, int from, int to, String key, int minIndent, int maxIndent) {
        for (int i = from; i < to && i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            int ind = indent(line);
            if (ind < minIndent || ind > maxIndent) continue;
            if (isKey(line, key)) return i;
        }
        return -1;
    }

    private static int blockEnd(List<String> lines, int keyLine, int keyIndent) {
        for (int i = keyLine + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            if (indent(line) <= keyIndent) return i;
        }
        return lines.size();
    }

    private static int profilesSpanEnd(List<String> lines, int profilesLine, int roleEnd) {
        String stripped = stripComment(lines.get(profilesLine)).strip();
        if (!"profiles:".equals(stripped)) return profilesLine + 1;
        int pIndent = indent(lines.get(profilesLine));
        int end = profilesLine + 1;
        while (end < roleEnd && end < lines.size()) {
            String line = lines.get(end);
            if (line.isBlank()) {
                end++;
                continue;
            }
            int ind = indent(line);
            if (ind <= pIndent) break;
            String content = line.stripLeading();
            if (content.startsWith("- ") || "-".equals(content) || content.startsWith("#")) {
                end++;
                continue;
            }
            break;
        }
        while (end > profilesLine + 1 && lines.get(end - 1).isBlank()) end--;
        return end;
    }

    private static int lastNonBlankBefore(List<String> lines, int end, int after) {
        for (int i = end - 1; i > after; i--) {
            if (!lines.get(i).isBlank()) return i + 1;
        }
        return end;
    }

    private static int existingChildIndent(List<String> lines, int parentLine, int parentEnd, int fallback) {
        if (parentLine < 0) return fallback;
        int parentIndent = indent(lines.get(parentLine));
        for (int i = parentLine + 1; i < parentEnd && i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            int ind = indent(line);
            if (ind > parentIndent) return ind;
        }
        return fallback;
    }

    private static void replaceRange(List<String> lines, int from, int to, List<String> replacement) {
        lines.subList(from, to).clear();
        lines.addAll(from, replacement);
    }

    private static boolean isBlankOrComment(String line) {
        String trimmed = line.strip();
        return trimmed.isEmpty() || trimmed.startsWith("#");
    }

    private static boolean isKey(String line, String key) {
        if (isBlankOrComment(line)) return false;
        String content = stripComment(line).stripLeading();
        if (!content.startsWith(key)) return false;
        int n = key.length();
        return n < content.length() && content.charAt(n) == ':';
    }

    private static int indent(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i;
    }

    private static String indentOf(int width) {
        return " ".repeat(Math.max(0, width));
    }

    private static String stripComment(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && inDouble) { i++; continue; }
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (c == '#' && !inSingle && !inDouble && (i == 0 || line.charAt(i - 1) == ' ')) {
                return line.substring(0, i);
            }
        }
        return line;
    }
}
