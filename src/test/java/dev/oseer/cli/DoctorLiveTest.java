package dev.oseer.cli;

import dev.oseer.config.Profile;
import dev.oseer.config.ProfileVerifier;
import dev.oseer.config.UserConfig;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** #39: `oseer doctor --live` asks each vendor CLI whether it starts, without stamping or spending. */
public final class DoctorLiveTest implements Suite {
    @Override public String name() { return "doctor-live"; }

    @Override public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-doctor-live-");
        try {
            Files.createDirectories(home.resolve("profiles"));
            profile(home, "agy-review", "google", "/opt/fake/agy", "");
            profile(home, "agy-visual", "google", "/opt/fake/agy", "");
            profile(home, "grok-review", "xai", "/opt/fake/grok",
                    "verification:\n  probe: \"/opt/fake/grok --prompt hi\"\n  expect: \"pong\"\n");
            profile(home, "codex-review", "openai", "/opt/fake/codex", "");
            profile(home, "spare", "anthropic", "/opt/fake/broken", "");
            new dev.oseer.config.ConnectionStore(home).add(new dev.oseer.config.Connection(
                    "stub", "custom", "openai_chat", "http://127.0.0.1:9/v1", "env:STUB_KEY", true));
            Files.writeString(home.resolve("profiles/api-one.yaml"),
                    "version: 1\nprofile: api-one\nrole: reviewer\nrunner: api\nconnection: stub\n"
                            + "model_vendor: deepseek\nmodel: m\nread_only: true\n");
            Files.writeString(home.resolve("policy.yaml"), """
                    version: 1
                    roles:
                      implementer: {profiles: [codex-review], strategy: first}
                      reviewer: {profiles: [agy-review, grok-review], strategy: first}
                    """);
            UserConfig user = UserConfig.load(home);

            FakeProber prober = new FakeProber();
            Map<String, Object> versions = DoctorLive.run(user, DoctorLive.Options.parse(new String[] {"doctor", "--live"}), prober);
            check.eq("version depth by default", "version", versions.get("depth"));
            check.eq("the default bound is short", 15L, versions.get("timeout_seconds"));
            check.eq("nothing is stamped", false, versions.get("stamps_changed"));
            check.eq("one --version call per distinct command", 4, prober.versionCalls.size());
            check.that("and the argv is only the command and --version",
                    prober.versionCalls.stream().allMatch(argv -> argv.size() == 2 && "--version".equals(argv.get(1))));
            check.eq("no model call at version depth", 0, prober.probeCalls.size());
            Map<String, Object> visual = row(versions, "agy-visual");
            check.eq("a profile sharing a command reuses its answer", "agy-review", visual.get("shared_with"));
            check.eq("and its status", "ok", visual.get("status"));
            check.eq("the version line is reported", "fake 1.0", row(versions, "agy-review").get("output"));
            Map<String, Object> api = row(versions, "api-one");
            check.eq("an api profile is never called", "skipped", api.get("status"));
            check.contains("and says how to check it instead", String.valueOf(api.get("reason")), "profiles --verify");
            check.that("no call ever named the api profile",
                    prober.versionCalls.stream().noneMatch(argv -> argv.toString().contains("api-one")));
            check.eq("a broken CLI outside the roster is listed", "failed", row(versions, "spare").get("status"));
            check.eq("with its error", "boom: not installed", row(versions, "spare").get("error"));
            check.eq("but does not fail doctor", true, versions.get("ok"));
            check.eq("failed lists it", List.of("spare"), versions.get("failed"));

            prober.failing.add("/opt/fake/codex");
            Map<String, Object> rosterDown = DoctorLive.run(user, DoctorLive.Options.parse(new String[] {"doctor", "--live"}), prober);
            check.eq("a roster CLI that does not start fails the live check", false, rosterDown.get("ok"));
            check.eq("and is named", List.of("codex-review"), rosterDown.get("failed_in_roster"));
            prober.failing.remove("/opt/fake/codex");

            prober.timingOut.add("/opt/fake/agy");
            Map<String, Object> slow = DoctorLive.run(user, DoctorLive.Options.parse(
                    new String[] {"doctor", "--live", "--live-timeout", "3"}), prober);
            check.eq("a hung CLI is a failure", "failed", row(slow, "agy-review").get("status"));
            check.eq("that says it timed out", "no answer within 3s", row(slow, "agy-review").get("error"));
            prober.timingOut.clear();

            prober.versionCalls.clear();
            Map<String, Object> probes = DoctorLive.run(user, DoctorLive.Options.parse(
                    new String[] {"doctor", "--probe", "--profile", "grok-review", "--profile", "codex-review"}), prober);
            check.eq("--probe implies --live and probe depth", "probe", probes.get("depth"));
            check.eq("with the longer bound", 180L, probes.get("timeout_seconds"));
            check.eq("--profile limits the rows", 2, ((List<?>) probes.get("profiles")).size());
            check.eq("the declared probe runs", List.of("grok-review"), prober.probeCalls);
            check.eq("its row says probe", "probe", row(probes, "grok-review").get("depth"));
            check.eq("and whether the expected answer came back", true, row(probes, "grok-review").get("answer_found"));
            check.eq("its transcript is kept away from the stamp's",
                    home.resolve("verification").resolve("live").toString(), prober.transcripts.get(0).toString());
            check.contains("a profile with no probe falls back to --version",
                    String.valueOf(row(probes, "codex-review").get("note")), "--version");
            check.eq("and is asked for its version", List.of(List.of("/opt/fake/codex", "--version")), prober.versionCalls);

            prober.probeFailing = true;
            Map<String, Object> failedProbe = DoctorLive.run(user, DoctorLive.Options.parse(
                    new String[] {"doctor", "--probe", "--profile", "grok-review"}), prober);
            check.eq("a probe that exits non-zero reports its own error, not the missing answer",
                    "auth failed", row(failedProbe, "grok-review").get("error"));
            prober.probeFailing = false;
            check.rejects("an unknown --profile is an error", "no profile named 'nope'", () -> DoctorLive.run(user,
                    DoctorLive.Options.parse(new String[] {"doctor", "--live", "--profile", "nope"}), prober));
            check.rejects("a trailing --profile needs a value", "--profile needs a value",
                    () -> DoctorLive.Options.parse(new String[] {"doctor", "--live", "--profile"}));
            check.rejects("so does --live-timeout", "--live-timeout needs a value",
                    () -> DoctorLive.Options.parse(new String[] {"doctor", "--live-timeout", "--probe"}));
            check.rejects("the bound is checked", "1..600", () -> DoctorLive.Options.parse(
                    new String[] {"doctor", "--live", "--live-timeout", "0"}));
            check.eq("plain doctor does not probe", false,
                    DoctorLive.Options.parse(new String[] {"doctor"}).live());

            Map<String, Object> doctor = DoctorReport.inspect(home, new ProcessRunner(),
                    DoctorLive.Options.parse(new String[] {"doctor", "--live"}), user, failingRoster());
            check.that("doctor carries the live section", doctor.get("live") instanceof Map<?, ?>);
            check.eq("and a failed roster CLI turns doctor red", false, doctor.get("ok"));
            check.contains("with a note naming it", String.valueOf(doctor.get("live_note")), "codex-review");
            Map<String, Object> plain = DoctorReport.inspect(home, new ProcessRunner(),
                    DoctorLive.Options.parse(new String[] {"doctor"}), user, failingRoster());
            check.that("without --live nothing is probed", !plain.containsKey("live"));

            Files.writeString(home.resolve("connections").resolve("broken.yaml"), "{{{ not a connection\n");
            DoctorLive.Prober refusing = DoctorLive.proberFor(user, new ProcessRunner());
            Map<String, Object> closed = DoctorLive.run(user, DoctorLive.Options.parse(new String[] {"doctor", "--live"}), refusing);
            check.eq("an unreadable connection file starts no CLI (fails closed)", "failed", row(closed, "codex-review").get("status"));
            check.contains("and says why", String.valueOf(row(closed, "codex-review").get("error")), "no CLI was started");
            check.eq("which fails doctor", false, closed.get("ok"));
            Files.delete(home.resolve("connections").resolve("broken.yaml"));

            spacedCommands(check);
            realVersionProbe(check, home);
            check.eq("first line is redacted and clipped", "token [redacted]",
                    DoctorLive.firstLine("\n  token sk-abcdefghijklmnopqrstuvwxyz0123456789\nsecond"));
        } finally {
            deleteTree(home);
        }
    }

    /** A real child process: a fake CLI that prints its version and a secret on stderr. */
    private static void realVersionProbe(Check check, Path home) throws Exception {
        if (dev.oseer.core.Platform.isWindows()) return; // the fake CLI is a POSIX script
        Path cli = home.resolve("fake-cli.sh");
        Files.writeString(cli, "#!/bin/sh\n[ \"$1\" = --version ] || exit 9\necho \"fake-cli 2.0 key=${FAKE_DOCTOR_KEY:-none}\"\n");
        cli.toFile().setExecutable(true);
        Path real = Files.createTempDirectory("oseer-doctor-live-real-");
        try {
            Files.createDirectories(real.resolve("profiles"));
            profile(real, "fake", "google", cli.toString(), "");
            UserConfig user = UserConfig.load(real);
            ProcessRunner processes = new ProcessRunner().withEnvironment(Map.of("FAKE_DOCTOR_KEY", "leak"));
            Map<String, Object> report = DoctorLive.run(user, DoctorLive.Options.parse(new String[] {"doctor", "--live"}),
                    DoctorLive.defaultProber(processes, Set.of("FAKE_DOCTOR_KEY")));
            Map<String, Object> row = row(report, "fake");
            check.eq("a real CLI answers --version", "ok", row.get("status"));
            check.eq("with its version line, and no registered credential in its environment",
                    "fake-cli 2.0 key=none", row.get("output"));
            Path probeCli = real.resolve("probe-cli.sh");
            Files.writeString(probeCli, "#!/bin/sh\necho \"pong key=${FAKE_DOCTOR_KEY:-none}\"\n");
            probeCli.toFile().setExecutable(true);
            profile(real, "probed", "google", probeCli.toString(),
                    "verification:\n  probe: \"" + probeCli + " hi\"\n  expect: \"pong\"\n");
            Map<String, Object> probed = DoctorLive.run(UserConfig.load(real), DoctorLive.Options.parse(
                    new String[] {"doctor", "--probe", "--profile", "probed"}),
                    DoctorLive.defaultProber(processes, Set.of("FAKE_DOCTOR_KEY")));
            check.eq("a real --probe passes", "ok", row(probed, "probed").get("status"));
            check.eq("and its child does not get the overridden credential either",
                    "pong key=none", row(probed, "probed").get("output"));
        } finally {
            deleteTree(real);
        }
    }

    /** A pinned path may contain spaces (C:\\Program Files); a bare name with one is not a command. */
    private static void spacedCommands(Check check) throws Exception {
        Path spaced = Files.createTempDirectory("oseer-doctor-live-spaced-");
        try {
            Files.createDirectories(spaced.resolve("profiles"));
            profile(spaced, "pinned", "google", "/opt/Program Files/agy", "");
            profile(spaced, "bare", "google", "my agy", "");
            FakeProber prober = new FakeProber();
            Map<String, Object> report = DoctorLive.run(UserConfig.load(spaced),
                    DoctorLive.Options.parse(new String[] {"doctor", "--live"}), prober);
            check.eq("a pinned path with a space is probed", "ok", row(report, "pinned").get("status"));
            check.eq("as one argv element", List.of(List.of("/opt/Program Files/agy", "--version")), prober.versionCalls);
            check.eq("a bare name with a space is skipped", "skipped", row(report, "bare").get("status"));
        } finally {
            deleteTree(spaced);
        }
    }

    private static DoctorLive.Prober failingRoster() {
        FakeProber prober = new FakeProber();
        prober.failing.add("/opt/fake/codex");
        return prober;
    }

    private static final class FakeProber implements DoctorLive.Prober {
        final List<List<String>> versionCalls = new ArrayList<>();
        final List<String> probeCalls = new ArrayList<>();
        final List<Path> transcripts = new ArrayList<>();
        final List<String> failing = new ArrayList<>();
        final List<String> timingOut = new ArrayList<>();
        boolean probeFailing;

        @Override
        public ProcessRunner.Result version(List<String> argv, Path directory, Duration timeout) {
            versionCalls.add(List.copyOf(argv));
            String command = argv.get(0);
            if (timingOut.contains(command)) {
                return new ProcessRunner.Result(argv, -1, true, timeout.toMillis(), "", "", false, false);
            }
            if (command.endsWith("broken") || failing.contains(command)) {
                return new ProcessRunner.Result(argv, 127, false, 3L, "", "boom: not installed", false, false);
            }
            return new ProcessRunner.Result(argv, 0, false, 5L, "fake 1.0\n", "", false, false);
        }

        @Override
        public ProfileVerifier.Probe probe(Profile profile, Path home, Duration timeout, Path transcripts) {
            probeCalls.add(profile.name());
            this.transcripts.add(transcripts);
            if (probeFailing) {
                return new ProfileVerifier.Probe(false, profile.verificationProbe(), 1, false, "", "auth failed",
                        null, List.of(), "pong", false);
            }
            return new ProfileVerifier.Probe(true, profile.verificationProbe(), 0, false, "pong", "",
                    transcripts.resolve(profile.name() + ".txt"), List.of(), "pong", true);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> row(Map<String, Object> report, String profile) {
        return ((List<Map<String, Object>>) report.get("profiles")).stream()
                .filter(row -> profile.equals(row.get("profile"))).findFirst().orElseThrow();
    }

    private static void profile(Path home, String name, String vendor, String command, String extra) throws Exception {
        Files.writeString(home.resolve("profiles").resolve(name + ".yaml"), """
                version: 1
                profile: %s
                role: reviewer
                vendor: %s
                model: m1
                command: "%s"
                read_only: true
                %s""".formatted(name, vendor, command, extra));
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
