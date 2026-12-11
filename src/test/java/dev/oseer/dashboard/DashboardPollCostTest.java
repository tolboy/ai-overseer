package dev.oseer.dashboard;

import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.execution.CredentialResolver;
import dev.oseer.execution.OsCredentialStore;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An open dashboard page polls /api/state every two seconds. A Windows vault read is a PowerShell
 * process tree, so the credential warnings in that snapshot must not read the vault per poll.
 */
public final class DashboardPollCostTest implements Suite {
    public String name() { return "dashboard-poll-cost"; }

    public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-poll-cost-");
        new UserSetup().run(home);
        Files.createDirectories(home.resolve("connections"));
        Files.writeString(home.resolve("connections/gateway.yaml"), """
                version: 1
                connection: gateway
                provider: openrouter
                protocol: openai_chat
                base_url: 'https://openrouter.ai/api/v1'
                auth:
                  type: api_key
                  credential_ref: os-store:oseer/gateway
                enabled: true
                """);
        Files.writeString(home.resolve("profiles/gateway-review.yaml"), """
                version: 1
                profile: gateway-review
                role: reviewer
                runner: api
                connection: gateway
                model_vendor: deepseek
                model: deepseek/deepseek-v4-flash
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits:
                  wall_clock_minutes: 5
                  max_output_tokens: 2048
                """);
        String policy = Files.readString(home.resolve("policy.yaml"));
        Files.writeString(home.resolve("policy.yaml"), policy.replaceFirst(
                "(?m)^(  reviewer:\\n    profiles: \\[)", "$1gateway-review, "));
        UserConfig user = UserConfig.load(home);
        check.that("the fixture reaches an OS-store connection",
                user.policy().roles().get("reviewer").profiles().contains("gateway-review"));

        AtomicInteger reads = new AtomicInteger();
        OsCredentialStore vault = new OsCredentialStore() {
            public boolean available() { return true; }
            public String read(String target) { reads.incrementAndGet(); return null; }
            public void write(String target, String secret) { throw new UnsupportedOperationException(); }
            public void delete(String target) { throw new UnsupportedOperationException(); }
        };
        Path project = Files.createTempDirectory("oseer-poll-cost-project-");
        CredentialResolver resolver = new CredentialResolver(name -> null, vault);

        // Before: the snapshot audited credentials itself, once per poll.
        for (int poll = 0; poll < 30; poll++) {
            DashboardState.snapshot(project, user, config ->
                    dev.oseer.execution.CredentialAudit.unresolved(config, resolver));
        }
        check.eq("an uncached snapshot reads the vault on each of 30 polls (60 s of an open page)", 30, reads.get());

        reads.set(0);
        AtomicLong now = new AtomicLong();
        CredentialWarnings warnings = new CredentialWarnings(resolver, now::get);
        Object first = null;
        for (int poll = 0; poll < 30; poll++) {
            var state = DashboardState.snapshot(project, user, warnings::get);
            if (first == null) first = state.get("credential_warnings");
            now.addAndGet(java.time.Duration.ofSeconds(2).toNanos());
        }
        check.eq("30 polls over 60 s read the vault once", 1, reads.get());
        check.contains("the cached warning still names the missing reference", String.valueOf(first),
                "os-store:oseer/gateway");

        now.addAndGet(CredentialWarnings.TTL.toNanos());
        warnings.get(user);
        check.eq("after the TTL the vault is read again", 2, reads.get());
        warnings.invalidate();
        warnings.get(user);
        check.eq("a dashboard edit invalidates the cache", 3, reads.get());
        Files.writeString(home.resolve("connections/gateway.yaml"),
                Files.readString(home.resolve("connections/gateway.yaml")).replace("enabled: true", "enabled: false"));
        warnings.get(UserConfig.load(home));
        check.eq("a connection disabled outside the dashboard is recomputed at once, without a vault read", 3, reads.get());
        check.eq("a disabled connection is not audited", 0, warnings.get(UserConfig.load(home)).size());

        // Phase 0: the Connections and Models pages ask CredentialResolver.status for every
        // connection on each load; on Windows each read is a PowerShell child.
        Files.writeString(home.resolve("connections/gateway.yaml"),
                Files.readString(home.resolve("connections/gateway.yaml")).replace("enabled: false", "enabled: true"));
        var gateway = UserConfig.load(home).connections().get("gateway");
        AtomicInteger valueReads = new AtomicInteger();
        java.util.Map<String, String> held = new java.util.concurrent.ConcurrentHashMap<>();
        OsCredentialStore windows = new OsCredentialStore() {
            public boolean available() { return true; }
            public String read(String target) { valueReads.incrementAndGet(); return held.get(target); }
            public void write(String target, String secret) { held.put(target, secret); }
            public void delete(String target) { held.remove(target); }
        };
        AtomicLong clock = new AtomicLong();
        var cachedStore = new dev.oseer.execution.PresenceCachingStore(windows, clock::get);
        CredentialResolver statuses = new CredentialResolver(name -> null, cachedStore);
        for (int load = 0; load < 20; load++) statuses.status(gateway);
        check.eq("20 page loads read the vault once for status", 1, valueReads.get());
        check.eq("an absent entry reports missing", "missing", statuses.status(gateway).get("state"));
        cachedStore.write("oseer/gateway", "sk-or-v1-" + "a".repeat(40));
        check.eq("a write through the store is seen at once", "ready", statuses.status(gateway).get("state"));
        int before = valueReads.get();
        statuses.status(gateway);
        check.eq("the next status is served from the cache", before, valueReads.get());
        cachedStore.delete("oseer/gateway");
        check.eq("a delete is seen at once", "missing", statuses.status(gateway).get("state"));
        held.put("oseer/gateway", "sk-or-v1-" + "b".repeat(40));
        check.eq("an outside change is not seen within the TTL", "missing", statuses.status(gateway).get("state"));
        clock.addAndGet(dev.oseer.execution.PresenceCachingStore.TTL.toNanos());
        check.eq("an outside change is seen after the TTL", "ready", statuses.status(gateway).get("state"));
        int dispatch = valueReads.get();
        check.that("dispatch still reads the live value", statuses.resolve(gateway) != null);
        check.eq("dispatch is never served from the presence cache", dispatch + 1, valueReads.get());

        // Concurrent startup requests must coalesce into a single vault probe per target.
        AtomicInteger concurrentReads = new AtomicInteger();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        OsCredentialStore slowVault = new OsCredentialStore() {
            public boolean available() { return true; }
            public String read(String target) {
                concurrentReads.incrementAndGet();
                entered.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return "sk-or-v1-" + "c".repeat(40);
            }
            public void write(String target, String secret) {}
            public void delete(String target) {}
        };
        var coalesced = new dev.oseer.execution.PresenceCachingStore(slowVault, clock::get);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<OsCredentialStore.Presence>>();
            for (int i = 0; i < 6; i++) futures.add(pool.submit(() -> coalesced.presence("oseer/gateway")));
            check.that("first caller entered slow vault", entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(50);
            release.countDown();
            for (var future : futures) {
                check.eq("every concurrent caller sees PRESENT", OsCredentialStore.Presence.PRESENT, future.get());
            }
        }
        check.eq("six concurrent presence checks hit the vault once", 1, concurrentReads.get());

    }
}
