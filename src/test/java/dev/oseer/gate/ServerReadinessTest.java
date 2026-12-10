package dev.oseer.gate;

import com.sun.net.httpserver.HttpServer;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** #38: the browser is pointed at a started dev server only once it actually answers. */
public final class ServerReadinessTest implements Suite {
    @Override public String name() { return "server-readiness"; }

    @Override public void run(Check check) throws Exception {
        slowStartingServerIsWaitedFor(check);
        serverThatNeverAnswersTimesOutClearly(check);
        serverErrorsAreNotReady(check);
        stalledServerKeepsTheBound(check);
        interruptIsACancellation(check);
    }

    /** A server that accepts and never answers: the probe's read timeout is clamped to the bound. */
    private static void stalledServerKeepsTheBound(Check check) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "stalled-server");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(pool);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        try {
            long started = System.nanoTime();
            ServerReadiness.Result result = ServerReadiness.await(url(server.getAddress().getPort()),
                    Duration.ofSeconds(1));
            long took = Duration.ofNanos(System.nanoTime() - started).toMillis();
            check.that("a stalled server is not ready", !result.ready());
            check.that("and the wait stays near its 1 s bound, not the 5 s read timeout (" + took + " ms)",
                    took < 3_000);
            check.that("the last answer names the clamped timeout, not 5s",
                    result.lastAnswer().startsWith("no answer within") && !result.lastAnswer().contains("5s"));
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** Interrupting the wait cancels it; it is not recorded as a server that never came up. */
    private static void interruptIsACancellation(Check check) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            requestReceived.countDown();
            try {
                releaseServer.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        int port = server.getAddress().getPort();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                ServerReadiness.await(url(port), Duration.ofSeconds(30));
            } catch (Throwable failure) {
                thrown.set(failure);
            }
        }, "readiness-interrupt-test");
        waiter.setDaemon(true);
        server.start();
        try {
            waiter.start();
            boolean probing = requestReceived.await(10, TimeUnit.SECONDS);
            check.that("the HTTP probe reaches the server before interruption", probing);
            if (!probing) return;
            waiter.interrupt();
            waiter.join(10_000);
            check.that("the wait ends promptly on an interrupt", !waiter.isAlive());
            check.that("with an InterruptedException, not a not-ready result",
                    thrown.get() instanceof InterruptedException);
        } finally {
            releaseServer.countDown();
            server.stop(0);
            waiter.interrupt();
            waiter.join(1_000);
        }
    }

    /** A dev server that binds its port 1.5 s after it was started, the way a cold one does. */
    private static void slowStartingServerIsWaitedFor(Check check) throws Exception {
        int port = freePort();
        AtomicReference<HttpServer> server = new AtomicReference<>();
        Thread starter = slowStart(port, 1_500, server, "ok");
        try {
            ServerReadiness.Result result = ServerReadiness.await(url(port), Duration.ofSeconds(20));
            check.that("a slow-starting server is waited for", result.ready());
            check.that("after more than one probe", result.attempts() > 1);
            check.that("and not before it bound its port", result.waitedMillis() >= 1_000);
            check.eq("the last answer is what made it ready", "HTTP 200", result.lastAnswer());
            check.contains("and the report says so", result.describe(url(port)), "answered after");
        } finally {
            starter.join(10_000);
            if (server.get() != null) server.get().stop(0);
        }
    }

    private static void serverThatNeverAnswersTimesOutClearly(Check check) throws Exception {
        int port = freePort();
        long started = System.nanoTime();
        ServerReadiness.Result result = ServerReadiness.await(url(port), Duration.ofSeconds(1));
        long took = Duration.ofNanos(System.nanoTime() - started).toMillis();
        check.that("nothing listening is not ready", !result.ready());
        check.that("and the wait is bounded", took < 10_000);
        check.eq("the last answer names the cause", "connection refused", result.lastAnswer());
        String message = result.describe(url(port));
        check.contains("the timeout message names the bound", message, "did not answer within 1s");
        check.contains("and the last answer", message, "connection refused");
        check.eq("the report row carries the bound", 1L, result.toMap().get("timeout_seconds"));
        check.eq("and the verdict", false, result.toMap().get("ready"));
    }

    /** A 503 while modules are optimised, then 200: ready only once it serves twice in a row. */
    private static void serverErrorsAreNotReady(Check check) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            int status = calls.incrementAndGet() <= 3 ? 503 : 200;
            byte[] body = "x".getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ServerReadiness.Result result = ServerReadiness.await(url(port), Duration.ofSeconds(20),
                    Duration.ofMillis(50), ServerReadiness.SETTLE_ANSWERS);
            check.that("a server that answers 5xx first is waited past", result.ready());
            check.eq("ready takes two good answers after three errors", 5, result.attempts());

            HttpServer failing = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            failing.createContext("/", exchange -> {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
            });
            failing.start();
            try {
                ServerReadiness.Result stuck = ServerReadiness.await(url(failing.getAddress().getPort()),
                        Duration.ofMillis(600), Duration.ofMillis(50), ServerReadiness.SETTLE_ANSWERS);
                check.that("a server stuck on 503 never counts as ready", !stuck.ready());
                check.eq("and the timeout says what it kept answering", "HTTP 503", stuck.lastAnswer());
            } finally {
                failing.stop(0);
            }
        } finally {
            server.stop(0);
        }
    }

    /** Binds {@code port} after {@code delayMillis} and serves {@code html} with status 200. */
    public static Thread slowStart(int port, long delayMillis, AtomicReference<HttpServer> into, String html) {
        Thread starter = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
                HttpServer server = HttpServer.create(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
                server.createContext("/", exchange -> {
                    byte[] body = html.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                server.start();
                into.set(server);
            } catch (Exception failed) {
                // the readiness check then times out, and the test says so
            }
        });
        starter.setDaemon(true);
        starter.start();
        return starter;
    }

    public static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    public static String url(int port) {
        return "http://127.0.0.1:" + port + "/";
    }
}
