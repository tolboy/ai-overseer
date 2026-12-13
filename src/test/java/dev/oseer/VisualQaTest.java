package dev.oseer;

import dev.oseer.cli.ProjectCommands;
import dev.oseer.config.ConfigLoader;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class VisualQaTest implements Suite {
    @Override public String name() { return "visual qa"; }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-visual-qa-");
        try {
            Path project = sandbox.resolve("app");
            Files.createDirectories(project.resolve("src"));
            Files.createDirectories(project.resolve(".oseer/tasks"));
            Files.writeString(project.resolve(".oseer/project.yaml"), """
                    version: 1
                    project: app
                    base_ref: HEAD
                    checks:
                      fast: ["echo ok"]
                    scopes:
                      code: ["src"]
                    defaults:
                      checks: fast
                    """);
            Files.writeString(project.resolve(".oseer/tasks/button.yaml"), """
                    version: 1
                    id: button
                    goal: Fix the Create button
                    scope: code
                    visual_qa:
                      required: true
                      scenarios: ["700x400: testid=create visible"]
                    """);
            Files.writeString(project.resolve("src/app.txt"), "x\n");
            git(project);
            ConfigLoader.Loaded loaded = new ConfigLoader().load(project, "button");
            VisualQaRunner.Outcome missing = new VisualQaRunner(new ProcessRunner(),
                    Path.of("definitely-missing-visual-qa.mjs")).run(loaded, "vq-missing");
            check.eq("missing adapter fails closed", "visual_qa_unavailable", missing.code());
            check.that("and does not pass", !missing.ok());

            waitBudgetChecks(check);
            upgradeHostileServerChecks(check);
            occupiedPortChecks(check, project);
            coldServerChecks(check, project);
            busyNetworkChecks(check, project);
            styleStepInBrowser(check, project);
            contractPreflightChecks(check, project);
            a11yRankingChecks(check, sandbox);
        } finally {
            deleteTree(sandbox);
        }
    }

    /**
     * The scenario grammar, asked before anything is paid.
     *
     * Run torch-1 spent a green implementer and a green independent review, then refused at the
     * browser stage because one scenario stated no assertion. That is a contract fault and the
     * operator's to fix; discovering it after the vendors have been billed is the defect.
     */
    private void contractPreflightChecks(Check check, Path project) throws Exception {
        ConfigLoader.Loaded loaded = new ConfigLoader().load(project, "button");

        // A missing adapter must not stop a run at preflight. Whether node and a browser exist
        // is the browser stage's business, and it has its own codes for saying so; refusing
        // here would trade one premature stop for another.
        check.eq("a missing adapter says nothing at preflight", null,
                new VisualQaRunner(new ProcessRunner(), Path.of("definitely-missing-visual-qa.mjs"))
                        .contractProblem(loaded));

        // Node is not a build dependency — `./build.sh && ./test.sh` must work on a bare JDK —
        // so the half of this that needs it is skipped rather than failed when it is absent.
        Path adapter = Path.of("scripts", "visual-qa.mjs").toAbsolutePath();
        Files.writeString(project.resolve(".oseer/tasks/unity.yaml"), """
                version: 1
                id: unity
                goal: Photograph the hop
                scope: code
                visual_qa:
                  required: true
                  evidence: agent
                  scenarios:
                    - "Play the Bakery campaign level. Photograph the hop-aside."
                """);
        check.eq("an agent camera is not a browser contract", null,
                new VisualQaRunner(new ProcessRunner(), adapter)
                        .contractProblem(new ConfigLoader().load(project, "unity")));

        if (!Files.isRegularFile(adapter) || !nodeAvailable()) return;

        browserIsStoppedOnFailure(check, adapter);

        check.eq("a contract that states an assertion passes preflight", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(loaded));

        Files.writeString(project.resolve(".oseer/tasks/silent.yaml"), """
                version: 1
                id: silent
                goal: Fix the Create button
                scope: code
                visual_qa:
                  required: true
                  scenarios: ["1280x720: wait 8"]
                """);
        ConfigLoader.Loaded silent = new ConfigLoader().load(project, "silent");
        String problem = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(silent);
        check.that("a scenario that only waits is caught before a vendor is paid", problem != null);
        check.contains("and the message says what to write instead", String.valueOf(problem),
                "only waits");

        Files.writeString(project.resolve(".oseer/tasks/until.yaml"), """
                version: 1
                id: until
                goal: Fix the Create button
                scope: code
                visual_qa:
                  required: true
                  scenarios: ["1280x720: testid=stage click -> wait-for=css=.hearth"]
                """);
        check.eq("wait-for is a sayable scenario", null,
                new VisualQaRunner(new ProcessRunner(), adapter)
                        .contractProblem(new ConfigLoader().load(project, "until")));

        // The rest of the grammar reads the last word as the assertion, so this is what an
        // operator writes — and what this module's own usage block used to document. Kept
        // inside the value it is the selector ".hearth visible", which no page matches: the
        // step would poll for its full 15 s and then report a control that is on the screen
        // as missing.
        check.eq("a wait-for that spells out `visible` means the same thing", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "spelled",
                                "1280x720: testid=stage click -> wait-for=css=.hearth visible")));
        String wrongWord = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                taskWith(project, "clicky", "1280x720: wait-for=css=.hearth click"));
        check.contains("but a wait-for cannot end in an assertion it does not make",
                String.valueOf(wrongWord), "cannot end in");

        String weak = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                taskWith(project, "copy", "1280x720: text=Save visible"));
        check.contains("a scenario that names its control only by copy is caught at preflight",
                String.valueOf(weak), "only by the copy on it");

        // The mixed contract is the whole point of asking per scenario: one anchored line
        // used to vouch for every other line in the file.
        check.contains("and one anchored scenario does not vouch for its neighbour",
                String.valueOf(new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "mixed", "1280x720: css=.panel visible",
                                "1280x720: text=Save visible"))),
                "text=Save visible");
        check.eq("a text= step alongside an anchored one is still fine", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "chained",
                                "1280x720: testid=save click -> text=Saved visible")));
        check.eq("and a console-only contract needs no locator at all", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "quiet", "1280x720: no-console-errors")));

        check.eq("press= on a testid is a sayable scenario", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "keyed", "1280x720: testid=dialog press=Escape")));
        check.eq("focused is a sayable assertion", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "focus", "1280x720: testid=field focused")));
        check.eq("a key with no target is a sayable step", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "barekey", "1280x720: press=Tab", "1280x720: press=a")));
        String unknown = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                taskWith(project, "blurry", "1280x720: testid=save blur=true"));
        check.contains("an unknown step is rejected before a vendor is paid",
                String.valueOf(unknown), "unknown step");
        check.contains("and the message names the step", String.valueOf(unknown), "blur=true");
        String badKey = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                taskWith(project, "misspelled", "1280x720: press=Esacpe"));
        check.contains("an unknown key is rejected", String.valueOf(badKey), "Esacpe");
        String typo = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                taskWith(project, "typo", "1280x720: typo=save visible"));
        check.contains("an unknown verb is rejected", String.valueOf(typo), "typo=save");

        // A CSS attribute may quote a space and a `verb=`. Splitting the whole step on
        // whitespace used to read `mode=y"]` as an unknown step and fail preflight.
        check.eq("a quoted css attribute is a selector, not an unknown step", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        quotedScenarios(project, "quoted-css",
                                "1280x720: css=[data-label=\"x mode=y\"] visible",
                                "1280x720: css=[data-label='x mode=y'] visible",
                                "1280x720: css=[data-label=\"x \\\"mode=y\\\" z\"] visible",
                                "1280x720: css=.panel mode\\=y visible",
                                "1280x720: wait-for=css=[data-label=\"x mode=y\"]",
                                "1280x720: wait-for=css=[data-label=\"x mode=y\"] visible",
                                "1280x720: testid=stage click -> wait-for=css=[data-label=\"x mode=y\"] visible")));
        String quotedUnknown = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                quotedScenarios(project, "quoted-blur",
                        "1280x720: css=[data-label=\"x mode=y\"] blur=true"));
        check.contains("an unknown step outside the quotes is still rejected",
                String.valueOf(quotedUnknown), "blur=true");
        String quotedWait = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                quotedScenarios(project, "quoted-wait",
                        "1280x720: wait-for=css=[data-label=\"x mode=y\"] blur=true"));
        check.contains("and so is one on a wait-for", String.valueOf(quotedWait), "blur=true");

        apostropheDoesNotSwallowAPress(check, project, adapter);
        scenariosSurviveAWindowsCommandLine(check);
        escapingFollowsJavasMode(check);
        inheritedKeyNamesAreRejected(check, project, adapter);
        styleStepGrammar(check, project, adapter);

        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        java.io.PrintStream previousOut = System.out;
        int validateExit;
        System.setOut(new java.io.PrintStream(buffer, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            validateExit = ProjectCommands.validate(project, "blurry");
        } finally {
            System.setOut(previousOut);
        }
        check.eq("oseer validate rejects the same unknown step dry-run stops on", 1, validateExit);
        String printed = buffer.toString(java.nio.charset.StandardCharsets.UTF_8);
        check.contains("and says it is a contract fault", printed, "visual_qa_contract_invalid");
        check.contains("with the adapter's message", printed, "blur=true");
        buffer.reset();
        System.setOut(new java.io.PrintStream(buffer, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            validateExit = ProjectCommands.validate(project, "keyed");
        } finally {
            System.setOut(previousOut);
        }
        check.eq("oseer validate accepts press= and focused", 0, validateExit);
    }

    /**
     * On Windows a child gets one command line, not an array. Java quotes an argument with
     * whitespace but leaves its inner double quotes bare, and node's parser drops them, so
     * {@code css=[data-label="Don't Save"]} arrived as {@code [data-label=Don't}. This replays
     * that path on any platform: Java's quoting, then the MSVC runtime's splitting.
     */
    private void scenariosSurviveAWindowsCommandLine(Check check) {
        List<String> scenarios = List.of(
                "1280x720: css=[data-label=\"Don't Save\"] press=Escape",
                "1280x720: css=[data-label=\"x mode=y\"] blur=true",
                "1280x720: wait-for=css=[data-label=\"x mode=y\"] blur=true",
                "1280x720: css=[data-label=\"x \\\"mode=y\\\" z\"] visible",
                "1280x720: css=[data-label='x mode=y'] visible",
                "1280x720: css=.panel mode\\=y visible",
                "plain");
        for (String scenario : scenarios) {
            List<String> raw = msvcrtSplit(javaWindowsQuote(scenario));
            List<String> escaped = msvcrtSplit(javaWindowsQuote(ProcessRunner.windowsEscaped(scenario)));
            check.eq("a Windows child receives the scenario intact: " + scenario,
                    List.of(scenario), escaped);
            if (scenario.contains("\"")) {
                check.that("and unescaped it would not: " + scenario, !raw.equals(List.of(scenario)));
            }
        }
    }

    /** The escaping decision mirrors OpenJDK in both allowAmbiguousCommands modes. */
    private void escapingFollowsJavasMode(Check check) {
        check.that("off Windows nothing is escaped",
                !ProcessRunner.needsManualEscaping("Linux", null, "node"));
        check.that("default (lenient) Windows JVM: Overseer escapes",
                ProcessRunner.needsManualEscaping("Windows 11", null, "node.exe"));
        check.that("lenient when the property is anything but false",
                ProcessRunner.needsManualEscaping("Windows 11", "true", "node.exe"));
        check.that("strict JVM already escapes: Overseer does not",
                !ProcessRunner.needsManualEscaping("Windows 11", "false", "C:\\node\\node.exe"));
        check.that("a padded value is lenient, exactly as in OpenJDK",
                ProcessRunner.needsManualEscaping("Windows 11", "false ", "node.exe"));
        check.that("strict, case-insensitive",
                !ProcessRunner.needsManualEscaping("Windows Server 2022", "FALSE", null));
        check.that("strict but a .cmd shim: Java does not escape, so Overseer does",
                ProcessRunner.needsManualEscaping("Windows 11", "false", "C:\\npm\\orca.CMD"));
        String scenario = "1280x720: css=[data-label=\"Don't Save\"] press=Escape";
        String strictArg = ProcessRunner.needsManualEscaping("Windows 11", "false", "node.exe")
                ? ProcessRunner.windowsEscaped(scenario) : scenario;
        check.eq("strict mode: node receives the scenario intact, not double-escaped",
                List.of(scenario), msvcrtSplit(javaStrictWindowsQuote(strictArg)));
        check.that("and double escaping would have corrupted it",
                !msvcrtSplit(javaStrictWindowsQuote(ProcessRunner.windowsEscaped(scenario)))
                        .equals(List.of(scenario)));
    }

    /** ProcessImpl with allowAmbiguousCommands=false (VERIFICATION_WIN32_SAFE). */
    private static String javaStrictWindowsQuote(String argument) {
        boolean needs = argument.isEmpty();
        for (char c : " \t\"<>&|^".toCharArray()) needs |= argument.indexOf(c) >= 0;
        if (!needs) return argument;
        StringBuilder out = new StringBuilder("\"");
        int backslashes = 0;
        for (char c : argument.toCharArray()) {
            if (c == '\\') { backslashes++; out.append(c); continue; }
            if (c == '"') { out.append("\\".repeat(backslashes)).append('\\'); }
            backslashes = 0;
            out.append(c);
        }
        out.append("\\".repeat(backslashes)).append('"');
        return out.toString();
    }

    /** What java.lang.ProcessImpl does to one argument on Windows. */
    private static String javaWindowsQuote(String argument) {
        boolean quoted = argument.length() >= 2 && argument.startsWith("\"") && argument.endsWith("\"");
        if (quoted || !(argument.isEmpty() || argument.contains(" ") || argument.contains("\t"))) {
            return argument;
        }
        return "\"" + argument + (argument.endsWith("\\") ? "\\" : "") + "\"";
    }

    /** How the MSVC runtime (and so node) splits a command line into arguments. */
    private static List<String> msvcrtSplit(String line) {
        List<String> arguments = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean any = false;
        int index = 0;
        while (index < line.length()) {
            char character = line.charAt(index);
            if (character == '\\') {
                int count = 0;
                while (index < line.length() && line.charAt(index) == '\\') { count++; index++; }
                if (index < line.length() && line.charAt(index) == '"') {
                    current.append("\\".repeat(count / 2));
                    if (count % 2 == 1) { current.append('"'); index++; }
                } else {
                    current.append("\\".repeat(count));
                }
                any = true;
                continue;
            }
            if (character == '"') {
                if (inQuotes && index + 1 < line.length() && line.charAt(index + 1) == '"') {
                    current.append('"');
                    index += 2;
                    continue;
                }
                inQuotes = !inQuotes;
                any = true;
                index++;
                continue;
            }
            if (!inQuotes && (character == ' ' || character == '\t')) {
                if (any) { arguments.add(current.toString()); current.setLength(0); any = false; }
                index++;
                continue;
            }
            current.append(character);
            any = true;
            index++;
        }
        if (any) arguments.add(current.toString());
        return arguments;
    }

    /**
     * `text=Don't Save press=Escape` used to validate and then search for the label
     * "Don't Save press=Escape". The apostrophe opened a quote that never closed,
     * so the press token never became a key.
     */
    @SuppressWarnings("unchecked")
    private void apostropheDoesNotSwallowAPress(Check check, Path project, Path adapter) throws Exception {
        ProcessRunner.Result parsed = new ProcessRunner().run(
                List.of(nodeExecutable(), adapter.toString(), "--validate-only",
                        "--scenario", ProcessRunner.argument("1280x720: css=.dialog visible -> text=Don't Save press=Escape"),
                        "--scenario", ProcessRunner.argument("1280x720: css=.dialog visible -> text=It's the user's file press=Enter"),
                        "--scenario", ProcessRunner.argument("1280x720: css=[data-label=\"Don't Save\"] press=Escape"),
                        "--scenario", ProcessRunner.argument("1280x720: css=[data-label='x mode=y'] visible")),
                project, Duration.ofSeconds(20));
        check.that("apostrophe scenarios validate", parsed.ok());
        Map<String, Object> body = Json.findLastObject(parsed.stdout());
        List<Map<String, Object>> scenarios = listOfMaps(body == null ? null : body.get("parsed"));
        check.eq("four scenarios were parsed", 4, scenarios.size());

        List<Map<String, Object>> dont = stepsOf(scenarios, 0);
        check.eq("the dialog step is unchanged", "css", dont.get(0).get("kind"));
        check.eq("and still asserts visible", "visible", dont.get(0).get("assertion"));
        check.eq("the label keeps the apostrophe", "Don't Save", dont.get(1).get("value"));
        check.eq("and press is the assertion", "press", dont.get(1).get("assertion"));
        check.eq("sending Escape", "Escape", dont.get(1).get("key"));
        check.eq("as a text matcher", "text", dont.get(1).get("kind"));

        List<Map<String, Object>> users = stepsOf(scenarios, 1);
        check.eq("a second apostrophe stays in the label", "It's the user's file",
                users.get(1).get("value"));
        check.eq("and that press is Enter", "Enter", users.get(1).get("key"));

        List<Map<String, Object>> quotedLabel = stepsOf(scenarios, 2);
        check.eq("an apostrophe inside double quotes stays in the selector",
                "[data-label=\"Don't Save\"]", quotedLabel.get(0).get("value"));
        check.eq("and the press after those quotes is still a press", "press",
                quotedLabel.get(0).get("assertion"));
        check.eq("of Escape", "Escape", quotedLabel.get(0).get("key"));

        List<Map<String, Object>> explicitQuote = stepsOf(scenarios, 3);
        check.eq("an explicit quoted span is still one selector",
                "[data-label='x mode=y']", explicitQuote.get(0).get("value"));
        check.eq("whose assertion is visible", "visible", explicitQuote.get(0).get("assertion"));
        check.eq("and not a press that was swallowed", null, explicitQuote.get(0).get("key"));
    }

    /** `constructor` and `__proto__` are inherited object properties, not keys. */
    private void inheritedKeyNamesAreRejected(Check check, Path project, Path adapter) throws Exception {
        for (String key : List.of("constructor", "__proto__", "toString")) {
            String id = "badkey-" + key.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "");
            String rejected = new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                    taskWith(project, id, "1280x720: press=" + key));
            check.contains("press=" + key + " is not a key", String.valueOf(rejected), key);
        }
        check.eq("a named key is still accepted", null,
                new VisualQaRunner(new ProcessRunner(), adapter).contractProblem(
                        taskWith(project, "goodkey", "1280x720: press=Escape")));
    }

    /**
     * `style=PROPERTY:VALUE`: which colour a lamp is painted, which a selector cannot say.
     * The grammar half, asked with no browser.
     */
    private void styleStepGrammar(Check check, Path project, Path adapter) throws Exception {
        ProcessRunner.Result parsed = new ProcessRunner().run(
                List.of(nodeExecutable(), adapter.toString(), "--validate-only",
                        "--scenario", ProcessRunner.argument(
                                "800x600: testid=next click -> css=.lamp.yellow.on style=background-color:#ffc107"),
                        "--scenario", ProcessRunner.argument(
                                "800x600: css=.lamp.red style=\"font-family:Arial Black\""),
                        "--scenario", ProcessRunner.argument(
                                "800x600: css=.lamp.red style=\"font-family:'a:b'\""),
                        "--scenario", ProcessRunner.argument(
                                "800x600: css=#note style=\"--note:'a -> b'\" -> css=#note visible")),
                project, Duration.ofSeconds(20));
        check.that("style scenarios validate", parsed.ok());
        Map<String, Object> body = Json.findLastObject(parsed.stdout());
        List<Map<String, Object>> scenarios = listOfMaps(body == null ? null : body.get("parsed"));
        check.eq("four style scenarios were parsed", 4, scenarios.size());
        List<Map<String, Object>> cssQuotes = stepsOf(scenarios, 2);
        check.eq("quotes inside the value are CSS and are kept",
                Map.of("property", "font-family", "expected", "'a:b'"),
                cssQuotes.isEmpty() ? null : cssQuotes.get(0).get("style"));
        List<Map<String, Object>> arrowInside = stepsOf(scenarios, 3);
        check.eq("an arrow inside a quoted value does not split the step", 2, arrowInside.size());
        check.eq("so the value keeps it",
                Map.of("property", "--note", "expected", "'a -> b'"),
                arrowInside.isEmpty() ? null : arrowInside.get(0).get("style"));
        List<Map<String, Object>> lamp = stepsOf(scenarios, 0);
        check.eq("the click before it is unchanged", "click", lamp.isEmpty() ? null : lamp.get(0).get("assertion"));
        Map<String, Object> styled = lamp.size() > 1 ? lamp.get(1) : Map.of();
        check.eq("style is the step's assertion", "style", styled.get("assertion"));
        check.eq("on the selector before it", ".lamp.yellow.on", styled.get("value"));
        check.eq("comparing that property and value",
                Map.of("property", "background-color", "expected", "#ffc107"), styled.get("style"));
        List<Map<String, Object>> quoted = stepsOf(scenarios, 1);
        check.eq("a quoted value keeps its space",
                Map.of("property", "font-family", "expected", "Arial Black"),
                quoted.isEmpty() ? null : quoted.get(0).get("style"));

        VisualQaRunner runner = new VisualQaRunner(new ProcessRunner(), adapter);
        check.eq("a style step on a css matcher is a sayable contract", null,
                runner.contractProblem(taskWith(project, "style-ok", "800x600: css=.lamp.red.on style=background-color:red")));
        check.contains("style needs a matcher", String.valueOf(runner.contractProblem(
                taskWith(project, "style-bare", "800x600: style=color:red"))), "needs a matcher");
        check.contains("style takes PROPERTY:VALUE", String.valueOf(runner.contractProblem(
                taskWith(project, "style-novalue", "800x600: css=.lamp style=color"))), "PROPERTY:VALUE");
        check.contains("an impossible property name is refused", String.valueOf(runner.contractProblem(
                taskWith(project, "style-badprop", "800x600: css=.lamp style=1color:red"))), "1color");
        check.contains("a second assertion before style is refused", String.valueOf(runner.contractProblem(
                taskWith(project, "style-twice", "800x600: css=.lamp visible style=color:red"))), "its own step");
        check.contains("style is the last word, not followed by another", String.valueOf(runner.contractProblem(
                taskWith(project, "style-notlast", "800x600: css=.lamp style=color:red visible"))), "last word");
        check.contains("an unquoted value with a space is told to quote it", String.valueOf(runner.contractProblem(
                taskWith(project, "style-space", "800x600: css=.lamp style=background-color:rgb(229, 57, 53)"))),
                "quote all of it");
        check.contains("spaces around = are refused before the run", String.valueOf(runner.contractProblem(
                taskWith(project, "style-spaced", "800x600: css=.lamp style = background-color:red"))), "no space");
        check.contains("so is a bare style= with the value after a space", String.valueOf(runner.contractProblem(
                taskWith(project, "style-spaced2", "800x600: css=.lamp style= background-color:red"))), "no space");
        check.contains("two style= in one step are refused", String.valueOf(runner.contractProblem(
                taskWith(project, "style-dup", "800x600: css=#own style=color:red style=color:blue"))), "one style= per step");
        check.contains("style and press are not one step", String.valueOf(runner.contractProblem(
                taskWith(project, "style-press", "800x600: testid=x style=color:red press=Escape"))), "not both");
        check.contains("a style step by copy alone is still a copy-only contract", String.valueOf(runner.contractProblem(
                taskWith(project, "style-copy", "800x600: text=Red style=color:red"))), "copy");

        // Values that mean something only on the element are refused before anything is paid:
        // resolving them there changed the page (PR #72 second review), elsewhere it is wrong.
        for (String[] relative : new String[][] {
                {"style-em", "800x600: css=#x style=width:2em", "\"em\" depends"},
                {"style-vw", "800x600: css=#x style=height:10vh", "\"vh\" depends"},
                {"style-pct", "800x600: css=#x style=width:50%", "percentage of width"},
                {"style-calc", "800x600: css=#x style=margin-left:calc(1em+5px)", "\"em\" depends"},
                {"style-inherit", "800x600: css=#x style=color:inherit", "\"inherit\" depends"},
                {"style-current", "800x600: css=#x style=border-top-color:currentcolor", "\"currentcolor\" depends"},
                // Verification of 10d1931 on PR #72: each of these failed a right page.
                {"style-lh", "800x600: css=#x style=line-height:1.5", "multiple of the element's font size"},
                {"style-auto", "800x600: css=#x style=width:auto", "laid out at"},
                {"style-maxc", "800x600: css=#x style=inline-size:max-content", "laid out at"},
                {"style-bolder", "800x600: css=#x style=font-weight:bolder", "parent's font"},
                {"style-larger", "800x600: css=#x style=font-size:larger", "parent's font"},
                {"style-inline", "800x600: css=#x style=inline-size:50%", "percentage of inline-size"},
                {"style-translate", "800x600: css=#x style=\"transform:translateX(50%)\"", "percentage of transform"},
                {"style-fr", "800x600: css=#x style=\"grid-template-columns:1fr 2fr\"", "\"fr\" depends"},
                {"style-mix", "800x600: css=#x style=\"color:color-mix(in srgb, currentcolor 50%, red)\"", "\"currentcolor\" depends"},
                {"style-lightdark", "800x600: css=#x style=\"color:light-dark(red, blue)\"", "color-scheme"},
                // Verification of 4a85056: the leading hyphen hid this one from \b.
                {"style-fill", "800x600: css=#x style=width:-webkit-fill-available", "laid out at"},
                {"style-lhcalc", "800x600: css=#x style=line-height:calc(1.5)", "multiple of the element's font size"},
                {"style-fontweight", "800x600: css=#x style=\"font:bolder 16px Arial\"", "parent's font"}}) {
            String refused = String.valueOf(runner.contractProblem(taskWith(project, relative[0], relative[1])));
            check.contains(relative[1] + " is refused as relative", refused, relative[2]);
            check.contains("with the way out", refused, "Write the value the browser computes");
        }
        for (String[] free : new String[][] {
                {"style-px", "800x600: css=#x style=width:40px"},
                {"style-calcpx", "800x600: css=#x style=width:calc(20px*2)"},
                {"style-bgpos", "800x600: css=#x style=background-position:50%"},
                {"style-opacitypct", "800x600: css=#x style=opacity:50%"},
                {"style-custom", "800x600: css=#x style=--gap:2em"},
                {"style-lhpx", "800x600: css=#x style=line-height:24px"},
                {"style-lhnormal", "800x600: css=#x style=line-height:normal"},
                {"style-weight", "800x600: css=#x style=font-weight:700"},
                {"style-autooverflow", "800x600: css=#x style=overflow:auto"},
                {"style-cursor", "800x600: css=#x style=cursor:auto"},
                // Verification of 4a85056: each was refused though it means the same anywhere.
                {"style-urlword", "800x600: css=#x style=background-image:url(/icons/currentcolor.svg)"},
                {"style-family", "800x600: css=#x style=\"font:16px Bolder Sans\""},
                {"style-lhzero", "800x600: css=#x style=line-height:0"},
                {"style-lhcalcpx", "800x600: css=#x style=line-height:calc(20px*1.5)"},
                {"style-tab", "800x600: css=#x\tstyle=color:red"}}) {
            check.eq(free[1] + " is context-free", null, runner.contractProblem(taskWith(project, free[0], free[1])));
        }
        check.contains("wait-for does not swallow a spaced style", String.valueOf(runner.contractProblem(
                taskWith(project, "style-waitfor", "800x600: wait-for=css=#x style = opacity:1"))), "wait-for takes one matcher");
        check.contains("a word after an unquoted value gets the quoting hint", String.valueOf(runner.contractProblem(
                taskWith(project, "style-mode", "800x600: css=#x style=--note:hello mode=on"))), "quote all of it");
        check.eq("an unquoted value ends at ->", null, runner.contractProblem(
                taskWith(project, "style-arrow", "800x600: css=#x style=opacity:1->css=#y style=opacity:0.5")));

        ProcessRunner.Result lexed = new ProcessRunner().run(
                List.of(nodeExecutable(), adapter.toString(), "--validate-only",
                        "--scenario", ProcessRunner.argument("800x600: css=#x style=--tag:a\\=b"),
                        "--scenario", ProcessRunner.argument("800x600: css=#x style=\"--note:'no-console-errors'\""),
                        "--scenario", ProcessRunner.argument("800x600: css=#x visible -> no-console-errors"),
                        "--scenario", ProcessRunner.argument("800x600: css=#a[x=\"1] visible -> css=#b visible"),
                        "--scenario", ProcessRunner.argument("800x600: css=#x style=\"color:hsl(0 100% 50%)\"")),
                project, Duration.ofSeconds(20));
        check.that("lexer scenarios validate", lexed.ok());
        Map<String, Object> lexedBody = Json.findLastObject(lexed.stdout());
        List<Map<String, Object>> lexedScenarios = listOfMaps(lexedBody == null ? null : lexedBody.get("parsed"));
        check.eq("five lexer scenarios were parsed", 5, lexedScenarios.size());
        if (lexedScenarios.size() == 5) {
            List<Map<String, Object>> escaped = stepsOf(lexedScenarios, 0);
            check.eq("a backslash later in the value keeps the step a style step", "style",
                    escaped.isEmpty() ? null : escaped.get(0).get("assertion"));
            check.eq("a quoted CSS string does not switch the console check on", Boolean.FALSE,
                    lexedScenarios.get(1).get("console"));
            check.eq("a no-console-errors step still does", Boolean.TRUE, lexedScenarios.get(2).get("console"));
            check.eq("an unbalanced quote in one step does not swallow the next ->", 2,
                    stepsOf(lexedScenarios, 3).size());
            check.eq("a colour function keeps its percentages",
                    Map.of("property", "color", "expected", "hsl(0 100% 50%)"),
                    stepsOf(lexedScenarios, 4).isEmpty() ? null : stepsOf(lexedScenarios, 4).get(0).get("style"));
        }
    }

    /**
     * The browser half. The page under test is only read; the expected value is resolved in a
     * blank page of the same browser. Each case below was a live false pass, false fail or
     * side effect in the two PR #72 reviews.
     */
    private void styleStepInBrowser(Check check, Path project) throws Exception {
        Path adapter = Path.of("scripts", "visual-qa.mjs").toAbsolutePath();
        if (!Files.isRegularFile(adapter) || !nodeAvailable() || browser() == null) return;
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = """
                    <html><head><style>
                    :root{--brand:#e53935}
                    .lamp{width:60px;height:60px;border-radius:50%;opacity:.3;transition:opacity .2s}
                    .lamp.on{opacity:1}
                    .red{background:#e53935}.yellow{background:#ffc107}.green{background:#43a047}
                    #box{width:400px}#half{width:50%;height:10px}
                    #x1{width:20px;font-size:20px;height:5px}#x1[style]{font-size:10px}
                    #vh{visibility:hidden}
                    #own{--local:red;color:var(--local)}
                    #tr{background-color:transparent}
                    #caps{--tag:Foo}
                    #lg{background-image:url(/Logo.svg);width:10px;height:10px}
                    #note{--note:'a -> b'}
                    #slow{transition:opacity 8s;opacity:1}#slow.go{opacity:.2}
                    #mark,#flag{display:none}
                    </style></head><body>
                    <div class="lamp red on"></div><div class="lamp yellow"></div><div class="lamp green"></div>
                    <button data-testid="next" onclick="var l=[...document.querySelectorAll('.lamp')];var i=l.findIndex(x=>x.classList.contains('on'));l[i].classList.remove('on');l[(i+1)%3].classList.add('on')">Next</button>
                    <div id="box"><div id="half"></div></div><div id="x1"></div><div id="vh">hidden</div>
                    <span id="sp">inline</span><div id="own">own</div><div id="tr">clear</div>
                    <div id="caps"></div><div id="lg"></div><div id="note"></div>
                    <div id="wrap"><div id="obs">observed</div></div><div id="slow">slow</div>
                    <div id="mark">the page saw a mutation</div><div id="flag">a transition was cancelled or the page was hidden</div>
                    <script>
                    setTimeout(function () { document.getElementById('slow').classList.add('go'); }, 50);
                    setTimeout(function () {
                      var seen = function () { document.getElementById('mark').style.display = 'block'; };
                      new MutationObserver(seen).observe(document.getElementById('obs'), { attributes: true });
                      new MutationObserver(seen).observe(document.getElementById('slow'), { attributes: true });
                      new MutationObserver(seen).observe(document.getElementById('wrap'), { childList: true });
                    }, 200);
                    var raise = function () { document.getElementById('flag').style.display = 'block'; };
                    document.getElementById('slow').addEventListener('transitioncancel', raise);
                    document.addEventListener('visibilitychange', function () { if (document.hidden) raise(); });
                    setTimeout(function () {
                      var late = document.createElement('div'); late.id = 'late'; document.body.appendChild(late);
                    }, 2500);
                    </script>
                    </body></html>
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Files.writeString(project.resolve(".oseer/tasks/lamps.yaml"), """
                    version: 1
                    id: lamps
                    goal: The lit lamp is painted in its own colour
                    scope: code
                    visual_qa:
                      required: true
                      url: "http://127.0.0.1:%d/"
                      scenarios:
                        - "800x600: css=.lamp.red.on style=background-color:#e53935"
                        - "800x600: css=.lamp.red.on style=background-color:rgb(229,57,53) -> css=.lamp.yellow style=opacity:0.3"
                        - "800x600: testid=next click -> css=.lamp.yellow.on style=background-color:#ffc107 -> css=.lamp.red style=opacity:0.3"
                        - "800x600: css=#half style=width:200px"
                        - "800x600: css=#x1 style=width:20px -> css=#x1 style=font-size:20px"
                        - "800x600: css=#sp style=display:inline"
                        - "800x600: css=#own style=color:var(--local)"
                        - '800x600: css=#own style="color:var(--local, var(--zzz))"'
                        - "800x600: css=.lamp.red style=background-color:var(--brand)"
                        - '800x600: css=#note style="--note:''a -> b''"'
                        - '800x600: css=#lg style="background-image:url(/Logo.svg)"'
                        - "800x600: css=#late style=opacity:1"
                        - "800x600: wait 1 -> css=#obs style=color:#000 -> css=#slow style=color:#000 -> css=#obs style=opacity:1 -> wait 1 -> css=#mark hidden -> css=#flag hidden"
                        - "800x600: css=#own style=color:VAR(--local)"
                    """.formatted(port));
            VisualQaRunner.Outcome lit = new VisualQaRunner(new ProcessRunner())
                    .run(new ConfigLoader().load(project, "lamps"), "vq-lamps");
            List<?> passed = lit.data() != null && lit.data().get("adapter") instanceof Map<?, ?> body
                    && body.get("scenarios") instanceof List<?> rows ? rows : List.of();
            check.eq("all fourteen right-value scenarios ran", 14, passed.size());
            if (passed.isEmpty()) check.eq("the adapter answered", "", String.valueOf(lit.data()));
            for (Object row : passed) {
                Map<?, ?> scenario = (Map<?, ?>) row;
                check.eq("passes: " + scenario.get("raw"), "true",
                        Boolean.TRUE.equals(scenario.get("ok")) ? "true" : String.valueOf(scenario.get("why")));
            }
            Map<?, ?> late = passed.size() == 14 ? (Map<?, ?>) passed.get(11) : Map.of();
            check.eq("a first style step waits for the element to exist", "present",
                    late.get("settle") instanceof Map<?, ?> settle ? settle.get("first_target_wait") : null);

            Files.writeString(project.resolve(".oseer/tasks/wrong-lamp.yaml"), """
                    version: 1
                    id: wrong-lamp
                    goal: The lit lamp is painted in its own colour
                    scope: code
                    visual_qa:
                      required: true
                      url: "http://127.0.0.1:%d/"
                      scenarios:
                        - "800x600: css=.lamp.red.on style=background-color:green"
                        - "800x600: css=#vh style=visibility:bogus"
                        - "800x600: css=#tr style=pointer-events:bogus"
                        - "800x600: css=#tr style=background-color:var(--missing)"
                        - "800x600: css=#caps style=--tag:foo"
                        - '800x600: css=#lg style="background-image:url(/logo.svg)"'
                        - "800x600: css=.lamp.yellow style=opacity:1"
                        - "800x600: css=.lamp.red style=opacity:var(--brand)"
                        - "800x600: css=#tr style=background-color:var(--missing,bogus)"
                        - "800x600: css=#x1 style=width:10px"
                    """.formatted(port));
            VisualQaRunner.Outcome wrong = new VisualQaRunner(new ProcessRunner())
                    .run(new ConfigLoader().load(project, "wrong-lamp"), "vq-wrong-lamp");
            check.eq("wrong values fail the stage", "visual_qa_failed", wrong.code());
            List<?> failed = wrong.data() != null && wrong.data().get("adapter") instanceof Map<?, ?> body
                    && body.get("scenarios") instanceof List<?> rows ? rows : List.of();
            check.eq("all ten wrong-value scenarios ran", 10, failed.size());
            String[][] expected = {
                    {"a lamp painted another colour names both colours", "rgb(229, 57, 53), expected green"},
                    {"a value the browser rejects fails", "does not accept \"bogus\""},
                    {"so does one for pointer-events", "does not accept \"bogus\""},
                    {"an undefined var() is not a default that matches", "does not define --missing"},
                    {"custom property values keep their case", "has --tag Foo"},
                    {"url() keeps its case", "Logo.svg"},
                    {"a transitioning lamp is judged as it is", "has opacity 0.3"},
                    {"a var() that is no value of the property is refused, not a default", "not a value of opacity"},
                    {"so is a fallback that is no value", "not a value of background-color"},
                    {"the cascade is the page's own: no [style] rule starts matching", "has width 20px"},
            };
            for (int index = 0; index < expected.length && index < failed.size(); index++) {
                Map<?, ?> scenario = (Map<?, ?>) failed.get(index);
                check.that(expected[index][0] + " (fails)", !Boolean.TRUE.equals(scenario.get("ok")));
                check.contains(expected[index][0], String.valueOf(scenario.get("why")), expected[index][1]);
            }
        } finally {
            server.stop(0);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> stepsOf(List<Map<String, Object>> scenarios, int index) {
        if (index >= scenarios.size()) return List.of();
        return listOfMaps(scenarios.get(index).get("steps"));
    }

    /**
     * Ranking the accessibility snapshot, asked the same way as `--validate-only`:
     * node, no browser, no output directory. Document order on a real page is the skip
     * link and the banner; the property to hold is that two hundred nodes of chrome
     * above the control still leave the control in the snapshot, and early.
     */
    @SuppressWarnings("unchecked")
    private void a11yRankingChecks(Check check, Path sandbox) throws Exception {
        Path adapter = Path.of("scripts", "visual-qa.mjs").toAbsolutePath();
        if (!Files.isRegularFile(adapter) || !nodeAvailable()) return;

        List<Object> nodes = new ArrayList<>();
        nodes.add(axNode("button", "Ghost", true, box(0, 0, 40, 12)));
        for (int i = 0; i < 200; i++) {
            nodes.add(axNode("heading", "Chrome " + i, false, box(0, i, 40, 12)));
        }
        nodes.add(axNode("button", "", false, box(400, 10, 80, 24)));
        Map<String, Object> saveBox = box(10, 400, 80, 32);
        nodes.add(axNode("button", "Save", false, saveBox));

        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("nodes", nodes);
        tree.put("probes", List.of(Map.of(
                "kind", "testid",
                "value", "save",
                "found", Map.of("x", 10, "y", 400, "width", 80, "height", 32, "text", "Save"))));
        Path treeFile = sandbox.resolve("a11y-tree.json");
        Files.writeString(treeFile, Json.write(tree));

        ProcessRunner.Result ranked = new ProcessRunner().run(
                List.of(nodeExecutable(), adapter.toString(),
                        "--rank-a11y",
                        "--scenario", "1280x720: testid=save visible",
                        "--tree", treeFile.toAbsolutePath().toString()),
                sandbox, Duration.ofSeconds(20));
        check.that("ranking answers without a browser", ranked.ok());
        Map<String, Object> body = Json.findLastObject(ranked.stdout());
        check.eq("and names itself as a ranking, not a contract check", "a11y_ranked",
                body == null ? null : body.get("code"));
        List<Map<String, Object>> a11y = listOfMaps(body == null ? null : body.get("a11y"));
        check.that("the snapshot stays bounded", a11y.size() <= 60);
        check.that("and is not empty", !a11y.isEmpty());
        check.eq("the control the scenario named is first, not lost under 200 chrome nodes",
                "Save", a11y.isEmpty() ? null : a11y.get(0).get("name"));
        check.eq("and it is a button", "button", a11y.isEmpty() ? null : a11y.get(0).get("role"));

        boolean unnamed = false;
        boolean ghost = false;
        boolean boxed = true;
        for (Map<String, Object> node : a11y) {
            if (!(node.get("box") instanceof Map<?, ?> box)
                    || !box.containsKey("x") || !box.containsKey("y")
                    || !box.containsKey("width") || !box.containsKey("height")) {
                boxed = false;
            }
            if ("button".equals(node.get("role")) && "".equals(node.get("name"))
                    && !Boolean.TRUE.equals(node.get("ignored"))) {
                unnamed = true;
            }
            if ("Ghost".equals(node.get("name"))) ghost = true;
        }
        check.that("every node in the snapshot carries a bounding box", boxed);
        check.that("an interactive node with no accessible name is kept", unnamed);
        check.that("an ignored node the scenario did not name is dropped", !ghost);

        Map<String, Object> ignoredSave = new LinkedHashMap<>();
        ignoredSave.put("nodes", List.of(axNode("button", "Save", true, saveBox)));
        ignoredSave.put("probes", List.of(Map.of(
                "kind", "testid", "value", "save",
                "found", Map.of("x", 10, "y", 400, "width", 80, "height", 32, "text", "Save"))));
        Path ignoredFile = sandbox.resolve("a11y-ignored.json");
        Files.writeString(ignoredFile, Json.write(ignoredSave));
        ProcessRunner.Result ignoredRank = new ProcessRunner().run(
                List.of(nodeExecutable(), adapter.toString(),
                        "--rank-a11y",
                        "--scenario", "1280x720: testid=save visible",
                        "--tree", ignoredFile.toAbsolutePath().toString()),
                sandbox, Duration.ofSeconds(20));
        Map<String, Object> ignoredBody = Json.findLastObject(ignoredRank.stdout());
        List<Map<String, Object>> ignoredA11y = listOfMaps(
                ignoredBody == null ? null : ignoredBody.get("a11y"));
        check.that("an ignored control the scenario named is kept as a finding",
                !ignoredA11y.isEmpty() && "Save".equals(ignoredA11y.get(0).get("name")));
        check.eq("and the ignored flag is still on it", Boolean.TRUE,
                ignoredA11y.isEmpty() ? null : ignoredA11y.get(0).get("ignored"));
    }

    private static Map<String, Object> axNode(String role, String name, boolean ignored,
                                              Map<String, Object> box) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("role", Map.of("value", role));
        node.put("name", Map.of("value", name));
        node.put("ignored", ignored);
        node.put("box", box);
        return node;
    }

    private static Map<String, Object> box(int x, int y, int width, int height) {
        Map<String, Object> box = new LinkedHashMap<>();
        box.put("x", x);
        box.put("y", y);
        box.put("width", width);
        box.put("height", height);
        return box;
    }

    private static String nodeExecutable() {
        return System.getProperty("os.name", "").toLowerCase().contains("win") ? "node.exe" : "node";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object raw) {
        if (!(raw instanceof List<?> rows)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : rows) {
            if (item instanceof Map<?, ?> map) out.add((Map<String, Object>) map);
        }
        return out;
    }

    /**
     * Like {@link #taskWith}, but the scenario is a YAML single-quoted scalar.
     * A double-quoted scalar would eat the quotes and backslashes a CSS attribute needs.
     */
    private static ConfigLoader.Loaded quotedScenarios(Path project, String id, String... scenarios)
            throws Exception {
        StringBuilder yaml = new StringBuilder("""
                version: 1
                id: %s
                goal: Fix the Create button
                scope: code
                visual_qa:
                  required: true
                  scenarios:
                """.formatted(id));
        for (String scenario : scenarios) {
            yaml.append("    - '").append(scenario.replace("'", "''")).append("'\n");
        }
        Files.writeString(project.resolve(".oseer/tasks/" + id + ".yaml"), yaml.toString());
        return new ConfigLoader().load(project, id);
    }

    /** A task whose only interesting part is its scenarios. */
    private static ConfigLoader.Loaded taskWith(Path project, String id, String... scenarios)
            throws Exception {
        StringBuilder yaml = new StringBuilder("""
                version: 1
                id: %s
                goal: Fix the Create button
                scope: code
                visual_qa:
                  required: true
                  scenarios:
                """.formatted(id));
        for (String scenario : scenarios) yaml.append("    - \"").append(scenario).append("\"\n");
        Files.writeString(project.resolve(".oseer/tasks/" + id + ".yaml"), yaml.toString());
        return new ConfigLoader().load(project, id);
    }

    /**
     * #44: the adapter's failure path called process.exit, which skips finally, so the
     * browser it had started and its temporary profile outlived every failed run. A fake
     * browser that never answers DevTools and forks a child stands in for Chrome here.
     */
    private static void browserIsStoppedOnFailure(Check check, Path adapter) throws Exception {
        if (dev.oseer.core.Platform.isWindows()) return; // the fake browser is a POSIX script
        Path dir = Files.createTempDirectory("oseer-vqa-leak-");
        Path fake = dir.resolve("fake-browser.sh");
        Files.writeString(fake, """
                #!/bin/sh
                for a in "$@"; do
                  case "$a" in --user-data-dir=*) printf '%s' "${a#--user-data-dir=}" > "$FAKE_DIR/profile";; esac
                done
                sleep 300 &
                echo $! > "$FAKE_DIR/child"
                echo $$ > "$FAKE_DIR/pid"
                wait
                """);
        fake.toFile().setExecutable(true);
        ProcessBuilder builder = new ProcessBuilder(nodeExecutable(), adapter.toString(),
                "--url", "http://127.0.0.1:9/", "--out", dir.resolve("out").toString(),
                "--browser", fake.toString(), "--scenario", "1280x720: testid=hello visible")
                .redirectErrorStream(true);
        builder.environment().put("FAKE_DIR", dir.toString());
        builder.environment().put("OSEER_VISUAL_QA_CDP_TIMEOUT_MS", "1500");
        Process node = builder.start();
        String output = new String(node.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        check.that("the adapter exits", node.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
        check.contains("a browser without DevTools is reported unavailable", output, "visual_qa_unavailable");
        check.eq("and with the unavailable exit code", 2, node.exitValue());
        long browserPid = Long.parseLong(Files.readString(dir.resolve("pid")).strip());
        long childPid = Long.parseLong(Files.readString(dir.resolve("child")).strip());
        Path profile = Path.of(Files.readString(dir.resolve("profile")).strip());
        check.that("the browser process is stopped", !alive(browserPid));
        check.that("and so is the process it forked", !alive(childPid));
        check.that("its temporary profile is removed", !Files.exists(profile));
        deleteTree(dir);
    }

    private static boolean alive(long pid) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            var handle = ProcessHandle.of(pid);
            if (handle.isEmpty() || !handle.get().isAlive()) return false;
            Thread.sleep(100);
        }
        return true;
    }

    private static boolean nodeAvailable() {
        try {
            return new ProcessRunner().run(
                    java.util.List.of(System.getProperty("os.name", "").toLowerCase().contains("win")
                            ? "node.exe" : "node", "--version"),
                    Path.of("."), java.time.Duration.ofSeconds(20)).ok();
        } catch (Exception noNode) {
            return false;
        }
    }

    /**
     * A task that declares its own start command, run while something else already answers at
     * its URL.
     *
     * This is not hypothetical. A live run of this harness against 127.0.0.1:4173 was served
     * by an unrelated SvelteKit app left running from another project, and the report was a
     * confident set of assertions about the wrong application. It failed that time, which was
     * luck. Overseer now refuses to guess whose server it found.
     */
    /**
     * A server that behaves the way a Node dev server with a WebSocket on the same port
     * behaves: an ordinary HTTP/1.1 request is answered, and one carrying `Connection:
     * Upgrade` is swallowed, because the WebSocket layer claimed it and then found it was
     * not a WebSocket.
     *
     * Java's HttpClient defaults to HTTP/2, and over cleartext that means it sends exactly
     * that upgrade. Measured against Vite 8: three timeouts out of three, while the same
     * request pinned to HTTP/1.1 came back 200 in 7-23 ms. A live run lost its whole visual
     * stage to it — `visual_qa_unavailable`, which stops with no fix round — over a server
     * whose own log said "ready in 1784 ms".
     */
    private void upgradeHostileServerChecks(Check check) throws Exception {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 4,
                java.net.InetAddress.getLoopbackAddress())) {
            Thread server = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (java.net.Socket client = socket.accept()) {
                        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                                client.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
                        boolean upgrade = false;
                        for (String line = reader.readLine();
                             line != null && !line.isEmpty(); line = reader.readLine()) {
                            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("connection:")
                                    && line.toLowerCase(java.util.Locale.ROOT).contains("upgrade")) {
                                upgrade = true;
                            }
                        }
                        if (upgrade) {
                            // Claimed by the WebSocket layer and never answered.
                            Thread.sleep(8_000);
                            continue;
                        }
                        client.getOutputStream().write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        client.getOutputStream().flush();
                    } catch (Exception stop) {
                        return;
                    }
                }
            });
            server.setDaemon(true);
            server.start();
            String url = "http://127.0.0.1:" + socket.getLocalPort() + "/";
            check.that("a server that swallows an h2c upgrade still answers the probe",
                    VisualQaRunner.httpOk(url));
        }
    }

    /**
     * A `wait` in a scenario is time the operator asked the page for. Charging it against
     * the fixed two-minute adapter ceiling turns a legal contract into
     * `visual_qa_unavailable` — a stop with no fix round, blaming the browser for a
     * contract that was doing exactly what it said.
     */
    private void waitBudgetChecks(Check check) {
        check.eq("no wait declared leaves the plain ceiling plus one settle bound", 120L + 15,
                VisualQaRunner.adapterBudget(java.util.List.of(
                        "1280x720: text=Create visible")).toSeconds());
        check.eq("declared waits are added on top", 120L + 30 + 45 + 2 * 15,
                VisualQaRunner.adapterBudget(java.util.List.of(
                        "1280x720: testid=stage click -> wait 30 -> css=.fire visible",
                        "700x400: testid=stage click -> wait 45s -> css=.fire visible")).toSeconds());
        check.eq("wait-for adds its poll ceiling", 120L + 15 + 15,
                VisualQaRunner.adapterBudget(java.util.List.of(
                        "1280x720: testid=stage click -> wait-for=css=.hearth")).toSeconds());
        check.eq("and are bounded, so a contract cannot ask for forever", 120L + 15 * 60 + 5 * 60,
                VisualQaRunner.adapterBudget(java.util.Collections.nCopies(400,
                        "1280x720: testid=stage click -> wait 100 -> css=.fire visible")).toSeconds());
    }

    private void occupiedPortChecks(Check check, Path project) throws Exception {
        try (java.net.ServerSocket squatter = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            int port = squatter.getLocalPort();
            Thread answering = Thread.ofVirtual().start(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try (java.net.Socket client = squatter.accept();
                         var out = client.getOutputStream()) {
                        // Read the request before answering it, the way a real server does.
                        // Writing a response and closing at once leaves the client request
                        // bytes unread in the receive buffer, and Windows answers a close
                        // with unread data by sending RST. That reset can reach the client
                        // before it has finished reading the response, and the probe then
                        // reports "nothing is serving this port" about a server that had
                        // already replied 200. About one run in three failed that way; the
                        // defect was in this double, not in the probe it was testing.
                        var request = new java.io.BufferedReader(new java.io.InputStreamReader(
                                client.getInputStream(),
                                java.nio.charset.StandardCharsets.US_ASCII));
                        for (String line = request.readLine();
                             line != null && !line.isEmpty(); line = request.readLine()) {
                            // the request head, drained
                        }
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nhi")
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        out.flush();
                    } catch (Exception done) {
                        return;
                    }
                }
            });
            try {
                Files.writeString(project.resolve(".oseer/tasks/occupied.yaml"), """
                        version: 1
                        id: occupied
                        goal: Check a page that something else is already serving
                        scope: code
                        visual_qa:
                          required: true
                          start: "echo this project would start its own server"
                          url: "http://127.0.0.1:%d/"
                          scenarios: ["1280x720: testid=save visible"]
                        """.formatted(port));
                ConfigLoader.Loaded loaded = new ConfigLoader().load(project, "occupied");
                VisualQaRunner.Outcome occupied = new VisualQaRunner(new ProcessRunner())
                        .run(loaded, "vq-occupied");
                check.eq("the probe sees the stranger", Boolean.TRUE,
                        occupied.data().get("already_answering"));
                check.eq("a stranger on the port is a refusal, not a silent substitution",
                        "visual_qa_port_occupied", occupied.code());
                check.that("and the run does not pass", !occupied.ok());
                check.contains("the report says what to do about it",
                        String.valueOf(occupied.data().get("message")), "stop it");
                check.eq("and records that the task asked to start its own server",
                        Boolean.TRUE, occupied.data().get("start_declared_by_task"));
            } finally {
                answering.interrupt();
            }
        }
    }

    /**
     * #38: a dev server that is slow to come up. The started command never serves, so the
     * stage has to stop on its readiness bound with a message that says the server never
     * came up, not on an assertion. Then a server that binds late and renders its control
     * late (a cold module load): the browser stage must wait for both and pass, where it
     * used to fail step 1 with `no element matched`.
     */
    private void coldServerChecks(Check check, Path project) throws Exception {
        int deadPort = dev.oseer.gate.ServerReadinessTest.freePort();
        Files.writeString(project.resolve(".oseer/tasks/cold.yaml"), """
                version: 1
                id: cold
                goal: Check a page whose dev server never comes up
                scope: code
                visual_qa:
                  required: true
                  start: "echo starting a server that never listens"
                  url: "http://127.0.0.1:%d/"
                  scenarios: ["1280x720: testid=save visible"]
                """.formatted(deadPort));
        VisualQaRunner.Outcome cold = new VisualQaRunner(new ProcessRunner())
                .withReadyTimeout(Duration.ofSeconds(2))
                .run(new ConfigLoader().load(project, "cold"), "vq-cold");
        check.eq("a server that never answers stops the stage as unavailable",
                "visual_qa_unavailable", cold.code());
        check.eq("with the reason recorded", "server_not_ready", cold.data().get("reason"));
        check.contains("and a message naming the bound", String.valueOf(cold.data().get("message")),
                "did not answer within 2s");
        check.contains("and the last answer", String.valueOf(cold.data().get("message")), "connection refused");
        check.that("the readiness row is kept as evidence", cold.data().get("readiness") instanceof Map<?, ?>);
        check.rejects("a non-positive bound is refused", "positive",
                () -> new VisualQaRunner(new ProcessRunner()).withReadyTimeout(Duration.ZERO));

        Path adapter = Path.of("scripts", "visual-qa.mjs").toAbsolutePath();
        if (!Files.isRegularFile(adapter) || !nodeAvailable() || browser() == null) return;
        int port = dev.oseer.gate.ServerReadinessTest.freePort();
        Files.writeString(project.resolve(".oseer/tasks/late.yaml"), """
                version: 1
                id: late
                goal: Check a page served by a cold dev server
                scope: code
                visual_qa:
                  required: true
                  start: "echo the test thread binds this port late"
                  url: "http://127.0.0.1:%d/"
                  scenarios: ["800x600: testid=late visible", "800x600: css=button visible"]
                """.formatted(port));
        java.util.concurrent.atomic.AtomicReference<com.sun.net.httpserver.HttpServer> server =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread starter = dev.oseer.gate.ServerReadinessTest.slowStart(port, 1_500, server, """
                <html><body><div id="app">optimizing dependencies</div><script>
                setTimeout(function () {
                  var button = document.createElement('button');
                  button.setAttribute('data-testid', 'late');
                  button.textContent = 'Late';
                  document.body.appendChild(button);
                }, 3000);
                </script></body></html>
                """);
        try {
            VisualQaRunner.Outcome late = new VisualQaRunner(new ProcessRunner())
                    .run(new ConfigLoader().load(project, "late"), "vq-late");
            check.eq("a late server and a late control pass once both are ready", "passed",
                    late.code() + ("passed".equals(late.code()) ? "" : " " + late.data().get("message")));
            if (!"passed".equals(late.code())) return;
            Map<?, ?> readiness = (Map<?, ?>) late.data().get("readiness");
            check.eq("the readiness wait is recorded", Boolean.TRUE, readiness.get("ready"));
            Map<?, ?> body = (Map<?, ?>) late.data().get("adapter");
            Map<?, ?> scenario = (Map<?, ?>) ((List<?>) body.get("scenarios")).get(0);
            Map<?, ?> settle = (Map<?, ?>) scenario.get("settle");
            check.eq("the adapter waited for the first step's control", Boolean.TRUE,
                    settle.get("first_target_visible"));
            // #39: two scenarios at one viewport used to write the same files, so the later
            // replaced the earlier and the narration and the report counted differently.
            Map<?, ?> second = (Map<?, ?>) ((List<?>) body.get("scenarios")).get(1);
            check.that("a second scenario at the same viewport keeps its own screenshot",
                    String.valueOf(second.get("screenshot")).endsWith("800x600-2.png"));
            List<?> images = (List<?>) late.data().get("image_evidence");
            check.eq("so every evidence entry is a distinct file", images.size(),
                    VisualQaRunner.screenshotCount(images));
        } finally {
            starter.join(10_000);
            if (server.get() != null) server.get().stop(0);
        }
    }

    /**
     * PR review M5: a page that holds a request open (a long poll, a streaming fetch) must not
     * use up the whole settle bound before step 1. The held request stops counting once it is
     * stale, the control that appears late is still waited for, and the settle ends well
     * before the 15 s default bound.
     */
    private void busyNetworkChecks(Check check, Path project) throws Exception {
        Path adapter = Path.of("scripts", "visual-qa.mjs").toAbsolutePath();
        if (!Files.isRegularFile(adapter) || !nodeAvailable() || browser() == null) return;
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "busy-network");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(pool);
        server.createContext("/poll", exchange -> {
            try {
                Thread.sleep(40_000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.createContext("/", exchange -> {
            byte[] body = """
                    <html><body><div id="app">loading</div><script>
                    fetch('/poll').catch(function () {});
                    setTimeout(function () {
                      var button = document.createElement('button');
                      button.setAttribute('data-testid', 'busy');
                      button.textContent = 'Busy';
                      document.body.appendChild(button);
                    }, 2000);
                    </script></body></html>
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Files.writeString(project.resolve(".oseer/tasks/busy.yaml"), """
                    version: 1
                    id: busy
                    goal: Check a page that keeps a request open
                    scope: code
                    visual_qa:
                      required: true
                      url: "http://127.0.0.1:%d/"
                      scenarios: ["800x600: testid=busy visible"]
                    """.formatted(server.getAddress().getPort()));
            VisualQaRunner.Outcome busy = new VisualQaRunner(new ProcessRunner())
                    .run(new ConfigLoader().load(project, "busy"), "vq-busy");
            check.eq("a page holding a request open still passes", "passed", busy.code());
            Map<?, ?> body = (Map<?, ?>) busy.data().get("adapter");
            Map<?, ?> scenario = (Map<?, ?>) ((List<?>) body.get("scenarios")).get(0);
            Map<?, ?> settle = (Map<?, ?>) scenario.get("settle");
            check.eq("the late control is still waited for", Boolean.TRUE, settle.get("first_target_visible"));
            long waited = ((Number) settle.get("waited_ms")).longValue();
            check.that("and the held request does not use up the settle bound (" + waited + " ms)",
                    waited < 12_000);
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** The adapter's own browser lookup, so this test runs exactly where the harness would. */
    private static String browser() {
        List<String> candidates = new ArrayList<>();
        String declared = System.getenv("OSEER_BROWSER");
        if (declared != null && !declared.isBlank()) candidates.add(declared);
        candidates.addAll(List.of(
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/microsoft-edge",
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
        return candidates.stream().filter(path -> Files.exists(Path.of(path))).findFirst().orElse(null);
    }

    private static void git(Path project) throws Exception {
        ProcessRunner runner = new ProcessRunner();
        for (String[] command : new String[][] {
                {"git", "init", "-q", "-b", "main", "."},
                {"git", "config", "user.email", "test@example.invalid"},
                {"git", "config", "user.name", "test"},
                {"git", "add", "-A"},
                {"git", "commit", "-qm", "base"}
        }) {
            runner.run(java.util.Arrays.asList(command), project, java.time.Duration.ofSeconds(30));
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                try { Files.deleteIfExists(path); } catch (Exception ignored) {}
            }
        }
    }
}
