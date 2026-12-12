package dev.oseer.execution;

import dev.oseer.config.UserSetup;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** One Antigravity login is one vendor card, however each agy profile spells its service. */
public final class VendorCardGroupingTest implements Suite {
    public String name() { return "vendor-card-grouping"; }

    @SuppressWarnings("unchecked")
    public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-vendor-cards-");
        new UserSetup().run(home);
        String template = Files.readString(home.resolve("profiles/agy-plan-review.yaml"));
        check.contains("the starter agy profile runs agy", template, "command: agy");
        String explicit = template.replace("profile: agy-plan-review", "profile: agy-opus-review")
                .replace("command: agy", "command: agy\nservice: google");
        Files.writeString(home.resolve("profiles/agy-opus-review.yaml"), explicit);
        String explicitNative = template.replace("profile: agy-plan-review", "profile: agy-plan-review-2")
                .replace("command: agy", "command: agy\nservice: antigravity");
        Files.writeString(home.resolve("profiles/agy-plan-review-2.yaml"), explicitNative);

        var service = new VendorSettingsService(home, Files.createTempDirectory("oseer-vendor-cards-project-"),
                name -> null, new ModelCheck(new dev.oseer.process.ProcessRunner(), name -> null, null), home,
                (client, executable, project, cliHome) -> null);
        List<Map<String, Object>> cards = (List<Map<String, Object>>) service.list().get("vendors");
        List<Map<String, Object>> antigravity = cards.stream()
                .filter(card -> String.valueOf(card.get("label")).contains("Antigravity")).toList();
        check.eq("one Antigravity card", 1, antigravity.size());
        List<String> profiles = (List<String>) antigravity.get(0).get("profiles");
        check.that("it holds the inferred agy profile", profiles.contains("agy-plan-review"));
        check.that("and the one that names its service google", profiles.contains("agy-opus-review"));
        check.that("and the one that names it antigravity", profiles.contains("agy-plan-review-2"));
        check.eq("labels are unique across cards", cards.size(),
                (int) cards.stream().map(card -> card.get("kind") + ":" + card.get("label") + ":" + card.get("id")).distinct().count());
        check.that("no Antigravity-labelled card is keyed by google",
                cards.stream().noneMatch(card -> "cli-provider-google".equals(card.get("id"))));
    }
}
