package dev.oseer.dashboard;

import dev.oseer.config.UserSetup;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Phase 1: the run board is the default screen; Next run and the language switch are gone. */
public final class PipelineBoardPageTest implements Suite {
    public String name() { return "pipeline-board-page"; }

    @SuppressWarnings("unchecked")
    public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-board-home-");
        new UserSetup().run(home);
        Path project = Files.createTempDirectory("oseer-board-project-");
        try (Dashboard server = new Dashboard(project, 0, null, home, name -> null);
             HttpClient client = HttpClient.newHttpClient()) {
            server.start();
            String page = get(client, server.url()).body();
            check.contains("the board is on the page", page, "id=\"panel-board\"");
            check.contains("Run is the first tab", page, "id=\"tab-board\" aria-controls=\"panel-board\" aria-selected=\"true\"");
            check.that("the Next run tab is gone", !page.contains("id=\"tab-next\""));
            check.that("the language switch is gone", !page.contains("id=\"lang-switch\""));
            check.contains("the rest is under More", page, "<details class=\"more\" id=\"tabs-more\"><summary>More</summary>");
            int board = page.indexOf("<section id=\"board\"");
            String boardHtml = page.substring(board, page.indexOf("</section>", board));
            check.that("the board carries no Cyrillic", boardHtml.codePoints().noneMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC));
            check.that("the board script has no unrendered message keys", !PipelineBoardUi.SCRIPT.contains("{{"));
            check.contains("drag rules live in one function", PipelineBoardUi.SCRIPT, "function canDrop(src,dst)");
            check.contains("preview sends a model per stage", PipelineBoardUi.SCRIPT, "p.model[stage.stage]=m");
            check.contains("a run that offers it gets the keep-code button", PipelineBoardUi.SCRIPT,
                    "if(j.advance_to_gates)row.append(gatesButton(j))");
            check.contains("which answers exactly advance-to-gates against the decision it saw",
                    PipelineBoardUi.SCRIPT, "decision:'advance-to-gates',note:'',confirm:true,expected_updated_at:j.advance_to_gates.updated_at");
            check.contains("after asking first", PipelineBoardUi.SCRIPT, "window.confirm(");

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
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
