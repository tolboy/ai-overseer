package dev.oseer.dashboard;

import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.execution.ModelCheck;
import dev.oseer.execution.VendorSettingsService;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Phase 1: the run board is the default screen; Next run and the language switch are gone. */
public final class PipelineBoardPageTest implements Suite {
    public String name() { return "pipeline-board-page"; }

    /**
     * Every inline script on the served page parses. The page is assembled from Java text blocks,
     * where an escape can vanish: twice on 2026-12-12 a script broke (a helper placed between
     * try and catch, an apostrophe whose backslash the text block ate) and every string check
     * here still passed while the board never loaded.
     */
    static void scriptsParse(Check check, String page) throws Exception {
        java.util.regex.Matcher scripts = java.util.regex.Pattern.compile("<script[^>]*>([\\s\\S]*?)</script>").matcher(page);
        int index = 0;
        while (scripts.find()) {
            Path file = Files.createTempFile("oseer-page-script-" + index + "-", ".js");
            Files.writeString(file, scripts.group(1));
            String node = System.getProperty("os.name", "").toLowerCase().contains("win") ? "node.exe" : "node";
            ProcessRunner.Result result;
            try {
                result = new ProcessRunner().run(List.of(node, "--check", file.toString()), file.getParent(),
                        java.time.Duration.ofSeconds(30), 64 * 1024);
            } catch (Exception noNode) {
                return;
            }
            check.that("page script " + index + " parses: " + result.stderr(), result.ok());
            Files.deleteIfExists(file);
            index++;
        }
        check.that("the page has its scripts", index > 0);
    }

    @SuppressWarnings("unchecked")
    public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-board-home-");
        new UserSetup().run(home);
        Path project = Files.createTempDirectory("oseer-board-project-");
        try (Dashboard server = new Dashboard(project, 0, null, home, name -> null);
             HttpClient client = HttpClient.newHttpClient()) {
            server.start();
            String page = get(client, server.url()).body();
            scriptsParse(check, page);
            check.contains("the board is on the page", page, "id=\"panel-board\"");
            check.contains("Run is the first tab", page, "id=\"tab-board\" aria-controls=\"panel-board\" aria-selected=\"true\"");
            check.that("the Next run tab is gone", !page.contains("id=\"tab-next\""));
            check.that("the language switch is gone", !page.contains("id=\"lang-switch\""));
            check.contains("the rest is under More", page, "<details class=\"more\" id=\"tabs-more\"><summary>More</summary>");
            int board = page.indexOf("<section id=\"board\"");
            String boardHtml = page.substring(board, page.indexOf("</section>", board));
            check.that("the board carries no Cyrillic", boardHtml.codePoints().noneMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC));
            check.that("the board script has no unrendered message keys", !PipelineBoardUi.SCRIPT.contains("{{"));
            // PR #70 UI follow-ups.
            check.contains("a running job can be stopped from the board", PipelineBoardUi.SCRIPT,
                    "api('/api/launch/cancel',{job})");
            check.that("Stop asks on the page, not in a browser dialog", !PipelineBoardUi.SCRIPT.contains("confirm('Stop"));
            check.contains("an unverified profile can be prepared from the board, primary or not", PipelineBoardUi.SCRIPT,
                    "box.append(make)}");
            check.contains("outside the non-primary branch", PipelineBoardUi.SCRIPT,
                    "if(slot.eligible===false&&slot.rejected==='profile_unverified')box.append(prepareButton(slot));");
            check.contains("Prepare asks first and sends the revision it showed", PipelineBoardUi.SCRIPT,
                    "body:JSON.stringify({name:p.name,revision:p.revision})");
            check.contains("a starting card ends when its job does", PipelineBoardUi.SCRIPT,
                    "if(j.state!=='running'){delete window.oseerStartingRuns[j.run_id]");
            check.contains("Start's title follows whether it can start", PipelineBoardUi.SCRIPT,
                    "$('board-start').title=ready?");
            check.contains("the preview lists the last failed checks of the cast", PipelineBoardUi.SCRIPT,
                    "for(const w of d.check_warnings||[])");
            check.contains("a started run shows before its record exists", PipelineBoardUi.SCRIPT,
                    "window.oseerStartingRuns[j.run_id]=");
            check.that("Start says why it is disabled", PipelineBoardUi.HTML.contains("Press Preview first"));
            check.contains("drag rules live in one function", PipelineBoardUi.SCRIPT, "function canDrop(src,dst)");
            check.contains("preview sends a model only when one was picked", PipelineBoardUi.SCRIPT,
                    "if(picked&&s.can_set_model)p.model[stage.stage]=picked");
            check.contains("and a profile only when it is not the default primary", PipelineBoardUi.SCRIPT,
                    "if(stage.virtual||s.profile!==(stage.would_run||base.order[0]))p.use[stage.stage]=s.profile");
            check.contains("and an effort only when one was picked", PipelineBoardUi.SCRIPT,
                    "if(effort)p.effort[stage.stage]=effort");
            check.contains("slot lookup stays inside the stage", PipelineBoardUi.SCRIPT,
                    "function slotOf(stage,profile){for(const x of stage.slots||[])");
            check.contains("load drops profiles the pipeline no longer offers", PipelineBoardUi.SCRIPT,
                    "const order=(prior.order||[]).filter(p=>known.has(p))");
            check.contains("the default effort stays while the slot has none saved", PipelineBoardUi.SCRIPT,
                    "if(!slot.effort)es.append(new Option('default',''))");
            check.contains("editing a model or effort pins that slots profile", PipelineBoardUi.SCRIPT,
                    "if((picked&&s.can_set_model)||effort)p.use[stage.stage]=s.profile");
            check.contains("a reload remembers that the person reordered", PipelineBoardUi.SCRIPT,
                    "prior.orderEdited");
            check.contains("a changed lineup drops the current preview", PipelineBoardUi.SCRIPT,
                    "if(lineupMoved){state.preview=null;invalidate()}");
            check.contains("reload snapshots params before updating stages", PipelineBoardUi.SCRIPT,
                    "const prevParams=hadChoice?JSON.stringify(params()):null;");
            check.contains("reload invalidates preview when normalized params change", PipelineBoardUi.SCRIPT,
                    "if(hadChoice&&prevParams!==JSON.stringify(params()))lineupMoved=true;");
            check.contains("reset writes chosen entries only for role stages", PipelineBoardUi.SCRIPT,
                    "state.chosen={};for(const s of state.stages)if(s.kind==='role')state.chosen[s.stage]=fresh(s);");
            check.that("the board script contains no innerHTML", !PipelineBoardUi.SCRIPT.contains("innerHTML"));
            check.contains("an added reviewer takes a vendor no active reviewer has", PipelineBoardUi.SCRIPT,
                    "!used.has(dev(sl))");
            check.contains("reload compares the previous stage with the choice then in force",
                    PipelineBoardUi.SCRIPT, "effectLine(previousStage,prior)");
            check.that("reset does not depend on a cached lineup",
                    !PipelineBoardUi.SCRIPT.contains("chosen.lineup") && !PipelineBoardUi.SCRIPT.contains(".lineup="));
            check.contains("a skipped cast row is neutral", PipelineBoardUi.SCRIPT,
                    "r.skipped?el('td','b-cap','skipped')");
            check.contains("an explicit model equal to the saved default is dropped", PipelineBoardUi.SCRIPT,
                    "slot.can_set_model&&prior.model[p]!==(slot.model||'')");
            check.contains("an explicit effort equal to the saved default is dropped", PipelineBoardUi.SCRIPT,
                    "prior.effort[p]!==(slot.effort||'')");
            check.contains("a removed primary is not promoted to a pin", PipelineBoardUi.SCRIPT,
                    "targetGone?(fresh(s).order||[]).slice()");
            check.contains("and that pin is cleared", PipelineBoardUi.SCRIPT,
                    "orderEdited:targetGone?false");
            check.contains("an unresolved row is not a checkmark", PipelineBoardUi.SCRIPT,
                    "const ok=!r.unresolved&&!r.refused&&!r.skipped");
            check.contains("profile-only drift names the profile", PipelineBoardUi.SCRIPT,
                    "chose profile '+m.expected_profile");
            check.contains("effort-only drift names the effort", PipelineBoardUi.SCRIPT,
                    "chose effort '+m.expected_effort");
            check.contains("connections and saved config reload the board", PipelineBoardUi.SCRIPT,
                    "document.addEventListener('oseer:connections-changed',load)");
            check.contains("and a saved config does too", PipelineBoardUi.SCRIPT,
                    "document.addEventListener('oseer:config-saved',load)");
            check.contains("the gates button fetches jobs once", PipelineBoardUi.SCRIPT, "fetchJobsOnce()");
            check.contains("and the poll loop is separate", PipelineBoardUi.SCRIPT, "function pollJobs()");
            check.that("the gates button does not schedule the poll",
                    !PipelineBoardUi.SCRIPT.contains("wait.then(jobs)"));
            check.contains("a run that offers it gets the keep-code button", PipelineBoardUi.SCRIPT,
                    "if(j.advance_to_gates)row.append(gatesButton(j))");
            check.contains("which answers exactly advance-to-gates against the decision it saw",
                    PipelineBoardUi.SCRIPT, "decision:'advance-to-gates',note:'',confirm:true,expected_updated_at:j.advance_to_gates.updated_at");
            check.contains("after asking first", PipelineBoardUi.SCRIPT, "window.confirm(");
            check.contains("ineligible fallback cannot be promoted", PipelineBoardUi.SCRIPT, "if(slot.eligible===false){make.disabled=true");
            check.contains("project field widens to show full paths", PipelineBoardUi.CSS, "label.b-project-field");

            HttpResponse<String> pipeline = get(client, server.url() + "api/pipeline");
            check.eq("GET /api/pipeline", 200, pipeline.statusCode());
            Map<String, Object> view = dev.oseer.json.Json.parseObject(pipeline.body());
            List<Map<String, Object>> stages = (List<Map<String, Object>>) view.get("stages");
            check.that("the starter workflow's stages are listed", stages.stream().anyMatch(s -> "implement".equals(s.get("stage"))));
            Map<String, Object> review = stages.stream().filter(s -> "review".equals(s.get("stage"))).findFirst().orElseThrow();
            List<Map<String, Object>> slots = (List<Map<String, Object>>) review.get("slots");
            Map<String, Object> claude = slots.stream().filter(s -> "claude-review".equals(s.get("profile"))).findFirst().orElse(null);
            check.that("the Claude review starter is offered", claude != null);
            check.eq("and its model can be changed per run", true, claude == null ? null : claude.get("can_set_model"));
            check.that("check stages carry no slots", stages.stream().filter(s -> "gates".equals(s.get("stage"))).allMatch(s -> !s.containsKey("slots")));

            Files.createDirectories(home.resolve("connections"));
            Files.writeString(home.resolve("connections/gateway.yaml"), """
                    version: 1
                    connection: gateway
                    provider: openrouter
                    protocol: openai_chat
                    base_url: 'https://openrouter.ai/api/v1'
                    auth:
                      type: api_key
                      credential_ref: env:BOARD_TEST_GATEWAY_KEY
                    enabled: true
                    """);
            Files.writeString(home.resolve("profiles/gateway-review.yaml"), """
                    version: 1
                    profile: gateway-review
                    role: reviewer
                    runner: api
                    connection: gateway
                    model_vendor: anthropic
                    model: claude-sonnet
                    read_only: true
                    prompt_template: prompts/reviewer.md
                    json_schema: schemas/reviewer.json
                    enforce_schema: true
                    limits:
                      wall_clock_minutes: 5
                      max_output_tokens: 2048
                    """);
            dev.oseer.config.UserConfig reloaded = dev.oseer.config.UserConfig.load(home);
            check.that("the API profile loaded", reloaded.profiles().containsKey("gateway-review"));
            List<Map<String, Object>> aliasModels = List.of(Map.of("id", "sonnet",
                    "label", "sonnet (Claude Code alias for the latest model)"));
            Map<String, Object> shown = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true)),
                            "strategy", "first"))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "label", "Claude", "catalog", Map.of(
                            "status", "available", "source", "Claude Code --help model aliases",
                            "warning", "Claude Code has no model list; these are the aliases its --help names",
                            "models", aliasModels))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    dev.oseer.config.UserConfig.load(home));
            Map<String, Object> aliasSlot = slot(shown, "review", "claude-review");
            check.eq("an alias-only catalog does not mark the saved model stale", false, aliasSlot.get("model_stale"));
            Map<String, Object> live = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "catalog", Map.of(
                            "status", "available", "freshness", "current", "stale", false,
                            "refresh_mode", "remote_metadata", "refreshed_live", true,
                            "models", List.of(Map.of("id", "sonnet", "label", "Sonnet"))))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    reloaded);
            Map<String, Object> liveSlot = slot(live, "review", "claude-review");
            check.eq("an authoritative live list that lacks the saved model is stale", true,
                    liveSlot.get("model_stale"));
            check.eq("and the badge says the list is live", "live", liveSlot.get("catalog"));
            Map<String, Object> advisory = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "catalog", Map.of(
                            "status", "available", "freshness", "current", "stale", false,
                            "refresh_mode", "cli_metadata", "refreshed_live", true,
                            "models", List.of(Map.of("id", "sonnet", "label", "Sonnet"))))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    reloaded);
            Map<String, Object> advisorySlot = slot(advisory, "review", "claude-review");
            check.eq("a cli_metadata snapshot is not an authoritative miss", false,
                    advisorySlot.get("model_stale"));
            check.eq("and the badge stays cached", "cached", advisorySlot.get("catalog"));
            check.eq("and it stays a hint", "saved model is not in this advisory list",
                    advisorySlot.get("model_hint"));
            Map<String, Object> cached = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "catalog", Map.of(
                            "status", "available", "stale", true, "freshness", "stale",
                            "models", List.of(Map.of("id", "sonnet", "label", "Sonnet"))))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    reloaded);
            check.eq("a stale catalog does not mark the model stale", false,
                    slot(cached, "review", "claude-review").get("model_stale"));
            Map<String, Object> localCache = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "catalog", Map.of(
                            "status", "available", "freshness", "current", "stale", false,
                            "refresh_mode", "local_cache",
                            "models", List.of(Map.of("id", "sonnet", "label", "Sonnet"))))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    reloaded);
            Map<String, Object> localSlot = slot(localCache, "review", "claude-review");
            check.eq("a local cache does not mark the saved model stale", false, localSlot.get("model_stale"));
            check.eq("and the badge says the list is cached", "cached", localSlot.get("catalog"));
            check.eq("and says the list is only advisory", "saved model is not in this advisory list",
                    localSlot.get("model_hint"));
            Map<String, Object> unknown = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "claude-review",
                            "candidates", List.of(Map.of("profile", "claude-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "claude", "catalog", Map.of(
                            "status", "available", "freshness", "unknown", "stale", false,
                            "models", List.of(Map.of("id", "sonnet", "label", "Sonnet"))))),
                            "profiles", List.of(Map.of("name", "claude-review", "vendor_id", "claude"))),
                    reloaded);
            Map<String, Object> unknownSlot = slot(unknown, "review", "claude-review");
            check.eq("an unknown freshness does not mark the saved model stale", false,
                    unknownSlot.get("model_stale"));
            check.eq("and keeps the advisory hint", "saved model is not in this advisory list",
                    unknownSlot.get("model_hint"));
            Map<String, Object> apiView = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "gateway-review",
                            "candidates", List.of(Map.of("profile", "gateway-review", "verified", false, "eligible", false))))),
                    Map.of("profiles", List.of(Map.of("name", "gateway-review", "vendor_id", "anthropic"))),
                    reloaded);
            Map<String, Object> apiSlot = slot(apiView, "review", "gateway-review");
            check.eq("an API profile cannot set a per-run model", false, apiSlot.get("can_set_model"));
            check.contains("and the note names the verification fingerprint",
                    String.valueOf(apiSlot.get("model_note")), "verification fingerprint");
            Map<String, Object> fixedLive = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "gateway-review",
                            "candidates", List.of(Map.of("profile", "gateway-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(Map.of("id", "api-gateway", "catalog", Map.of(
                            "status", "available", "freshness", "current", "stale", false,
                            "refresh_mode", "remote_metadata", "refreshed_live", true,
                            "models", List.of(Map.of("id", "other-model", "label", "Other"))))),
                            "profiles", List.of(Map.of("name", "gateway-review", "vendor_id", "api-gateway"))),
                    reloaded);
            Map<String, Object> fixedSlot = slot(fixedLive, "review", "gateway-review");
            check.eq("a fixed-model slot is not blocked by a fresh catalog miss", false,
                    fixedSlot.get("model_stale"));
            check.eq("and the miss is only a hint", "saved model is not in this advisory list",
                    fixedSlot.get("model_hint"));
            UserConfig loaded = UserConfig.load(home);
            String fingerprint = loaded.connections().get("gateway").fingerprint();
            Files.createDirectories(home.resolve("vendors"));
            Files.writeString(home.resolve("vendors/api-gateway-catalog.json"), Json.write(Map.of(
                    "configuration", fingerprint,
                    "status", "available",
                    "fetched_at", Instant.now().toString(),
                    "models", List.of(Map.of("id", "other-model", "label", "Other")))));
            Map<String, Object> listed = new VendorSettingsService(home, project, name -> null,
                    new ModelCheck(new ProcessRunner()), home).list();
            Map<String, Object> persistedVendor = ((List<Map<String, Object>>) listed.get("vendors")).stream()
                    .filter(row -> "api-gateway".equals(row.get("id"))).findFirst().orElseThrow();
            check.that("a catalog read from disk was not refreshed in this process",
                    !Boolean.TRUE.equals(((Map<?, ?>) persistedVendor.get("catalog")).get("refreshed_live")));
            Map<String, Object> persistedView = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "review", "kind", "role", "would_run", "gateway-review",
                            "candidates", List.of(Map.of("profile", "gateway-review", "verified", true, "eligible", true))))),
                    Map.of("vendors", List.of(persistedVendor),
                            "profiles", List.of(Map.of("name", "gateway-review", "vendor_id", "api-gateway"))),
                    loaded);
            Map<String, Object> persistedSlot = slot(persistedView, "review", "gateway-review");
            check.eq("a persisted current catalog does not mark the saved model stale", false,
                    persistedSlot.get("model_stale"));
            // The badge reports age, not provenance: a list fetched within a day reads as live,
            // while model_stale above still treats it as advisory.
            check.eq("a list fetched today is not called old", "live", persistedSlot.get("catalog"));
            check.eq("with an advisory hint", "saved model is not in this advisory list",
                    persistedSlot.get("model_hint"));

            Files.writeString(home.resolve("profiles/grok-writer.yaml"), """
                    version: 1
                    profile: grok-writer
                    role: implementer
                    vendor: x-ai
                    command: grok
                    runner: direct
                    read_only: false
                    model: grok-code-fast-1
                    args: ["--model", "{{model}}"]
                    limits: { wall_clock_minutes: 5 }
                    """);
            Path cliHome = Files.createTempDirectory("oseer-board-cli-");
            Files.createDirectories(cliHome.resolve(".grok"));
            Files.writeString(cliHome.resolve(".grok/models_cache.json"), Json.write(Map.of(
                    "fetched_at", Instant.now().toString(),
                    "models", Map.of("other", Map.of("info", Map.of(
                            "id", "grok-other", "name", "Other", "hidden", false))))));
            VendorSettingsService grok = new VendorSettingsService(home, project, name -> null,
                    new ModelCheck(new ProcessRunner()), cliHome,
                    (cli, executable, proj, root) -> new VendorSettingsService.CliCatalogResult(
                            List.of(Map.of("model", "grok-other", "displayName", "Other")),
                            "fixture", Instant.now().toString(), "unknown"));
            UserConfig grokUser = UserConfig.load(home);
            String grokVendor = VendorSettingsService.displayVendorId(grokUser.profiles().get("grok-writer"));
            grok.refresh(Set.of(grokVendor));
            Map<String, Object> grokListed = grok.list();
            Map<String, Object> grokCard = ((List<Map<String, Object>>) grokListed.get("vendors")).stream()
                    .filter(row -> grokVendor.equals(row.get("id"))).findFirst().orElseThrow();
            Map<?, ?> grokCatalog = (Map<?, ?>) grokCard.get("catalog");
            check.eq("the Grok cache loaded as an available list", "available", grokCatalog.get("status"));
            check.eq("and the loader calls that list CLI metadata", "cli_metadata", grokCatalog.get("refresh_mode"));
            check.that("a Grok CLI refresh is not a live remote catalog",
                    !Boolean.TRUE.equals(grokCatalog.get("refreshed_live")));
            Map<String, Object> grokView = PipelineView.of(Map.of("stages", List.of(Map.of(
                            "stage", "implement", "kind", "role", "would_run", "grok-writer",
                            "candidates", List.of(Map.of("profile", "grok-writer", "verified", true, "eligible", true))))),
                    Map.of("vendors", grokListed.get("vendors"),
                            "profiles", List.of(Map.of("name", "grok-writer", "vendor_id", grokVendor))),
                    grokUser);
            Map<String, Object> grokSlot = slot(grokView, "implement", "grok-writer");
            check.eq("the Grok slot can still change its model", true, grokSlot.get("can_set_model"));
            check.eq("a valid model missing from the Grok cache is not stale", false, grokSlot.get("model_stale"));
            check.eq("a Grok list fetched today is not called old", "live", grokSlot.get("catalog"));

            // Linked git worktree discovery: runs written inside a worktree appear in /api/state and /api/runs.
            Path linkedWt = Files.createTempDirectory("oseer-board-linked-wt-");
            Path wtMeta = project.resolve(".git/worktrees/wt-live");
            Files.createDirectories(wtMeta);
            Files.writeString(linkedWt.resolve(".git"), "gitdir: " + wtMeta.toAbsolutePath() + "\n");
            Files.writeString(wtMeta.resolve("gitdir"), linkedWt.resolve(".git").toAbsolutePath() + "\n");
            Path wtRun = linkedWt.resolve(".oseer/runs/run-from-wt");
            Files.createDirectories(wtRun);
            Files.writeString(wtRun.resolve("task-run.json"), Json.write(Map.of(
                    "run_id", "run-from-wt", "task_id", "wt-task", "ok", true,
                    "reason", "ready_for_human", "steps", List.of())));
            check.eq("locateRunRoot finds a run stored in a linked worktree",
                    linkedWt.toAbsolutePath().normalize(), DashboardState.locateRunRoot(project, "run-from-wt"));
            Map<String, Object> wtState = DashboardState.snapshot(project, loaded);
            List<Map<String, Object>> wtRuns = (List<Map<String, Object>>) wtState.get("runs");
            check.that("DashboardState includes runs from linked git worktrees",
                    wtRuns.stream().anyMatch(r -> "run-from-wt".equals(r.get("run_id"))));

            // Launcher job timeline fallback: a job that failed before writing run.json returns 200 with cause, not 404.
            Path jobDir = home.resolve("ui-jobs/job-0123456789");
            Files.createDirectories(jobDir);
            Files.writeString(jobDir.resolve("job.json"), Json.write(Map.ofEntries(
                    Map.entry("id", "job-0123456789"), Map.entry("kind", "do"), Map.entry("label", "do · check-fail"),
                    Map.entry("project", project.toAbsolutePath().normalize().toString()),
                    Map.entry("worktree", project.toAbsolutePath().normalize().toString()),
                    Map.entry("steps", 1L), Map.entry("step", 0L), Map.entry("run_id", "run-prefail"), Map.entry("state", "failed"),
                    Map.entry("exit_code", 1L), Map.entry("started_at", Instant.now().minusSeconds(10).toString()),
                    Map.entry("ended_at", Instant.now().toString()))));
            Files.writeString(jobDir.resolve("stdout-0.json"), Json.write(Map.of(
                    "ok", false, "code", "model_check_failed", "run_id", "run-prefail",
                    "model_check", Map.of("ok", false, "results", List.of(
                            Map.of("profile", "orca-visual@medium", "ok", false, "code", "check_orca_failed"))))));
            server.enableLauncher(new RunLauncher(home, project));
            HttpResponse<String> fallbackTimeline = get(client, server.url() + "api/runs/run-prefail?job=job-0123456789");
            check.eq("failed pre-reservation job returns 200 timeline instead of 404", 200, fallbackTimeline.statusCode());
            Map<String, Object> fallbackBody = Json.parseObject(fallbackTimeline.body());
            check.eq("fallback timeline carries failure reason", "model_check_failed", fallbackBody.get("reason"));
            List<Map<String, Object>> causes = (List<Map<String, Object>>) fallbackBody.get("stop_causes");
            check.that("fallback timeline names the failed pre-run check",
                    causes != null && causes.size() == 1 && "check_orca_failed".equals(causes.get(0).get("code")));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> slot(Map<String, Object> view, String stage, String profile) {
        List<Map<String, Object>> stages = (List<Map<String, Object>>) view.get("stages");
        Map<String, Object> found = stages.stream().filter(s -> stage.equals(s.get("stage"))).findFirst().orElseThrow();
        List<Map<String, Object>> slots = (List<Map<String, Object>>) found.get("slots");
        return slots.stream().filter(s -> profile.equals(s.get("profile"))).findFirst().orElseThrow();
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
