package dev.oseer.execution;

import dev.oseer.config.*;
import dev.oseer.json.Json;
import dev.oseer.testing.*;
import java.nio.file.*;
import java.util.*;

/** Model/connection admission and exact gateway level discovery, without paid calls. */
public final class EffortCapabilitiesTest implements Suite {
    private static final String OBSERVED_AT=java.time.Instant.now().toString();
    public String name(){return "effort-capabilities";}
    public void run(Check check)throws Exception {
        Path home=Files.createTempDirectory("oseer-effort-catalog-");
        var connection=new Connection("fixture","custom","openai_chat","http://127.0.0.1:9876/v1",null,true);
        new ConnectionStore(home).add(connection);
        var profile=Profile.parse("""
                version: 1
                profile: reader
                role: reviewer
                runner: api
                connection: fixture
                model_vendor: openai
                model: openai/gpt-6-example
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                limits: {max_output_tokens: 1024}
                ""","fixture").withConnection(connection,home);
        var declared=Map.of("reasoning",Map.of("supported_efforts",List.of("max","medium","low","none","ultra"),"mandatory",true));
        var row=VendorSettingsService.apiModel(connection,profile.model(),null,declared);
        check.eq("gateway model levels are exact and ordered",List.of("low","medium","max"),row.get("efforts"));
        check.eq("discovered wire field is explicit","openrouter_reasoning",row.get("effort_delivery"));
        check.eq("missing metadata exposes no effort",List.of(),VendorSettingsService.apiModel(connection,"test/plain",null,Map.of()).get("efforts"));
        var all=new LinkedHashMap<String,Object>();all.put("supported_efforts",null);
        check.eq("null metadata accepts every documented gateway level",EffortCapabilities.API_LEVELS,
                VendorSettingsService.apiModel(connection,"test/all",null,Map.of("reasoning",all)).get("efforts"));
        var user=UserConfig.load(home);
        check.eq("API never inherits CLI built-in guesses",List.of(),new EffortCapabilities(home,user).levels(profile));
        write(home,connection,row,false);
        var capabilities=new EffortCapabilities(home,user);
        check.eq("catalog levels reach API registry",List.of("low","medium","max"),capabilities.levels(profile));
        check.eq("registry records transport","openrouter_reasoning",capabilities.describe(profile).get("delivery"));
        check.eq("registry retains observation date",OBSERVED_AT,capabilities.describe(profile).get("observed_at"));
        check.eq("supported explicit effort is admitted",null,EffortCapabilities.problem(profile.withEffort("max")));
        check.eq("unsupported effort fails before dispatch","role_effort_unsupported",EffortCapabilities.problem(profile.withEffort("high")));
        var override=new RunOverride(Map.of(),Map.of("review","max"),Map.of());
        check.eq("API overlay passes exact supported level",null,override.problem("review",profile,Map.of()));
        check.eq("API overlay actually changes dispatched profile","max",override.adapt("review",profile,Map.of()).effort());
        check.that("unsupported overlay is refused",new RunOverride(Map.of(),Map.of("review","high"),Map.of()).problem("review",profile,Map.of())!=null);
        var noDelivery=new LinkedHashMap<>(row);noDelivery.remove("effort_delivery");write(home,connection,noDelivery,false);
        check.eq("old catalog without delivery proof cannot enable effort","role_effort_unsupported",EffortCapabilities.problem(profile.withEffort("medium")));
        write(home,connection,row,true);
        check.eq("stale catalog does not authorize API effort","role_effort_unsupported",EffortCapabilities.problem(profile.withEffort("medium")));
        write(home,connection,row,false);
        Files.createDirectories(home.resolve("prompts")); Files.createDirectories(home.resolve("schemas"));
        Files.writeString(home.resolve("prompts/reviewer.md"),"Review {{goal}} and return the artifact.");
        Files.writeString(home.resolve("schemas/reviewer.json"),"{}");
        var settings=new ModelSettingsService(home,home,ignored->null);
        var saved=settings.apply("save-profile",Map.of("name","reader","revision","absent","model",profile.model(),
                "vendor","openai","connection","fixture","kind","reviewer","effort","medium"));
        check.eq("settings can create API profile with supported effort",200,saved.status());
        Path profileFile=home.resolve("profiles/reader.yaml");
        check.eq("saved API effort survives reload","medium",UserConfig.load(home).profiles().get("reader").effort());
        Path policy=home.resolve("policy.yaml");
        Files.writeString(policy,"version: 1\nroles:\n  reviewer:\n    profiles: [reader]\n    strategy: first\n");
        var roster=new RoleRosterEditor(home);
        var changedEffort=roster.apply(Map.of("revision",ModelSettingsService.revision(policy),"role","reviewer","strategy","first",
                "slots",List.of(Map.of("profile","reader","revision",ModelSettingsService.revision(profileFile),"model",profile.model(),"effort","max"))));
        check.eq("role editor binds API effort without inventing CLI args",200,changedEffort.status());
        check.eq("role edit persists exact API effort","max",UserConfig.load(home).profiles().get("reader").effort());
        var refused=settings.apply("save-profile",Map.of("name","reader","revision",ModelSettingsService.revision(profileFile),
                "model",profile.model(),"vendor","openai","connection","fixture","effort","high"));
        check.eq("settings reject unsupported API level",400,refused.status());
        check.eq("refused settings preserve saved effort","max",UserConfig.load(home).profiles().get("reader").effort());
        var changed=new Connection("fixture","custom","openai_chat","http://127.0.0.1:9877/v1",null,true);
        check.eq("connection change invalidates catalog levels",List.of(),new EffortCapabilities(home,
                new UserConfig(home,user.policy(),user.profiles(),Map.of(),false,Map.of("fixture",changed))).levels(profile));
        check.eq("no effort remains compatible without registry",null,EffortCapabilities.problem(profile));
        check.rejects("local HTTP runner still refuses effort",null,()->Profile.parse("""
                version: 1
                profile: local
                role: reviewer
                runner: local
                endpoint: http://127.0.0.1:9876/run
                effort: medium
                read_only: true
                ""","fixture"));

        // CLI profiles (grok-4.7-build-fast, agy gemini-4-*) expose built-in effort levels
        // even when a CLI catalog omits efforts (e.g. `agy models` prints id/label only).
        var grokFast = Profile.parse("""
                version: 1
                profile: grok-fast
                role: reviewer
                vendor: grok
                service: x-ai
                command: grok
                runner: direct
                model: grok-4.7-build-fast
                effort: xhigh
                args: ["--model", "{{model}}", "--reasoning-effort", "{{effort}}"]
                read_only: true
                """, "fixture");
        check.eq("grok-4.7-build-fast inherits grok-4.7 CLI effort levels",
                List.of("low", "medium", "high", "xhigh"),
                new EffortCapabilities(home, user).levels(grokFast));
        var agyWriter = Profile.parse("""
                version: 1
                profile: agy-writer
                role: implementer
                vendor: google
                service: antigravity
                command: agy
                runner: direct
                model: gemini-4-neon-high
                effort: high
                args: ["--model", "{{model}}", "--effort", "{{effort}}"]
                read_only: false
                """, "fixture");
        check.eq("agy gemini-4 writer exposes CLI effort levels",
                List.of("low", "medium", "high", "xhigh"),
                new EffortCapabilities(home, user).levels(agyWriter));
        UserConfig agyUser = new UserConfig(home, user.policy(), Map.of(agyWriter.name(), agyWriter), Map.of(), true, user.connections());
        String agyVendor = VendorSettingsService.displayVendorId(agyWriter);
        Files.writeString(home.resolve("vendors/" + agyVendor + "-catalog.json"), Json.write(Map.of(
                "status", "available", "stale", false,
                "configuration", VendorSettingsService.catalogConfiguration(agyUser, agyWriter),
                "source", "Antigravity CLI agy models", "fetched_at", OBSERVED_AT,
                "models", List.of(Map.of("id", "gemini-4-neon-high", "label", "Gemini 4 Neon (High)", "efforts", List.of())))));
        check.eq("CLI catalog with empty efforts still falls back to built-in CLI efforts",
                List.of("low", "medium", "high", "xhigh"),
                new EffortCapabilities(home, agyUser).levels(agyWriter));
        check.eq("describe reports builtin table when CLI catalog omits efforts",
                "builtin_compatibility_table",
                new EffortCapabilities(home, agyUser).describe(agyWriter).get("source"));
        Files.writeString(home.resolve("vendors/" + agyVendor + "-catalog.json"), Json.write(Map.of(
                "status", "available", "stale", false,
                "configuration", VendorSettingsService.catalogConfiguration(agyUser, agyWriter),
                "source", "Antigravity CLI agy models", "fetched_at", OBSERVED_AT,
                "models", List.of(
                        Map.of("id", "gemini-4-neon-high", "label", "Gemini 4 Neon (High)", "efforts", List.of()),
                        Map.of("id", "gemini-4-other", "label", "Gemini 4 Other", "efforts", List.of("low", "high"))))));
        check.eq("effort-reporting CLI catalog with explicitly empty model overrides built-in levels",
                List.of(),
                new EffortCapabilities(home, agyUser).levels(agyWriter));
        check.eq("describe reports model_catalog for explicitly empty model in effort-reporting catalog",
                "model_catalog",
                new EffortCapabilities(home, agyUser).describe(agyWriter).get("source"));
        // Regression: a CLI profile with model: null (e.g. codex-visual-qa) must not throw NPE
        // inside ImmutableCollections.MapN.containsKey(null) once the CLI catalog is populated.
        var noModel = Profile.parse("""
                version: 1
                profile: agy-default-model
                role: reviewer
                vendor: google
                service: antigravity
                command: agy
                runner: direct
                effort: medium
                args: ["--effort", "{{effort}}"]
                read_only: true
                """, "fixture");
        UserConfig mixedUser = new UserConfig(home, user.policy(),
                Map.of(agyWriter.name(), agyWriter, noModel.name(), noModel), Map.of(), true, user.connections());
        Files.writeString(home.resolve("vendors/" + agyVendor + "-catalog.json"), Json.write(Map.of(
                "status", "available", "stale", false,
                "configuration", VendorSettingsService.catalogConfiguration(mixedUser, agyWriter),
                "source", "Antigravity CLI agy models", "fetched_at", OBSERVED_AT,
                "models", List.of(Map.of("id", "gemini-4-neon-high", "label", "Gemini 4 Neon (High)", "efforts", List.of())))));
        var mixedCaps = new EffortCapabilities(home, mixedUser);
        mixedCaps.levels(agyWriter); // populates catalog cache for agyVendor
        check.eq("profile with null model does not NPE in describe() when catalog is cached",
                "unavailable", mixedCaps.describe(noModel).get("source"));
        check.eq("agy strips conflicting effort suffix from --model when effort differs",
                "gemini-4-neon", CliCommandBuilder.effectiveCliModel(agyWriter.withModel("gemini-4-neon-medium").withEffort("low")));
        check.eq("agy keeps effort-suffixed --model when effort matches",
                "gemini-4-neon-high", CliCommandBuilder.effectiveCliModel(agyWriter));
        check.eq("non-agy CLI model is untouched by effort suffix normalization",
                "grok-4.7-build-fast", CliCommandBuilder.effectiveCliModel(grokFast.withEffort("low")));
    }
    private static void write(Path home,Connection connection,Map<String,Object> model,boolean stale)throws Exception{
        Files.createDirectories(home.resolve("vendors"));
        Files.writeString(home.resolve("vendors/api-fixture-catalog.json"),Json.write(Map.of(
                "status","available","stale",stale,"configuration",connection.fingerprint(),
                "source","fixture models endpoint","fetched_at",OBSERVED_AT,"models",List.of(model))));
    }
}
