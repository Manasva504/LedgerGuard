package com.ledgerguard.crash;

import static org.assertj.core.api.Assertions.fail;

import com.ledgerguard.payments.PaymentCheckpoints.Checkpoint;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The application running as a real, separate operating-system process ({@link CrashTestApplication}),
 * pointed at a given database. {@link #kill()} ends it with {@link Process#destroyForcibly()}:
 * TerminateProcess on Windows, SIGKILL on Linux. No shutdown hook, finally block or connection close runs.
 *
 * <p>The child's classpath is this build's: target/classes, target/test-classes and every dependency jar
 * listed in target/test-classpath.txt (written by maven-dependency-plugin). It is passed in a Java argument
 * file, because a command line that long would exceed Windows' 32 767-character limit.
 */
final class AppProcess implements AutoCloseable {

    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final Path WORK_DIR = Path.of("target", "crash-tests");

    private final Process process;
    private final int port;
    private final String applicationName;
    private final Path log;
    private final Path marker;

    private AppProcess(Process process, int port, String applicationName, Path log, Path marker) {
        this.process = process;
        this.port = port;
        this.applicationName = applicationName;
        this.log = log;
        this.marker = marker;
    }

    /**
     * Starts the application and waits until GET /health answers 200.
     *
     * @param pauseAt the checkpoint to pause the first payment at, or null for none
     */
    static AppProcess start(String name, PostgreSQLContainer db, Checkpoint pauseAt) throws Exception {
        Files.createDirectories(WORK_DIR);
        String id = name + "-" + COUNTER.incrementAndGet();
        String applicationName = "crash-" + id;
        Path log = WORK_DIR.resolve(id + ".log").toAbsolutePath();
        Path marker = WORK_DIR.resolve(id + ".paused").toAbsolutePath();
        Files.deleteIfExists(marker);
        int port = freePort();

        List<String> args = new ArrayList<>(List.of(
                "-Xmx384m",
                "-XX:TieredStopAtLevel=1",
                "-cp", classpath(),
                CrashTestApplication.class.getName(),
                "--server.port=" + port,
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--spring.datasource.password=" + db.getPassword(),
                // Lets the test find this process's database sessions in pg_stat_activity.
                "--spring.datasource.hikari.data-source-properties.ApplicationName=" + applicationName,
                "--spring.main.banner-mode=off",
                // No risk service runs for the crash tests: nothing listens on port 9 of 127.0.0.1, so every
                // payment is decided by the fallback rules (D7), the way production behaves with the service down.
                "--ledgerguard.risk.url=http://127.0.0.1:9"));
        if (pauseAt != null) {
            args.add("--ledgerguard.crash.pause-at=" + pauseAt.name());
            args.add("--ledgerguard.crash.marker-file=" + marker);
        }
        Path argFile = WORK_DIR.resolve(id + ".args").toAbsolutePath();
        Files.write(argFile, args.stream().map(AppProcess::quote).toList());

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "@" + argFile)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        AppProcess app = new AppProcess(process, port, applicationName, log, marker);
        try {
            app.awaitHealthy(Duration.ofSeconds(90));
        } catch (Throwable e) {
            app.close();
            throw e;
        }
        return app;
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    /** The JDBC ApplicationName of this process's database connections. */
    String applicationName() {
        return applicationName;
    }

    /** Waits until a payment has reached the pause checkpoint and is blocked there. */
    void awaitPaused(Duration limit) throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!Files.exists(marker)) {
            if (!process.isAlive()) {
                fail("application exited before pausing; log:\n" + logTail());
            }
            if (System.nanoTime() > deadline) {
                fail("application did not pause within " + limit.toSeconds() + " s; log:\n" + logTail());
            }
            Thread.sleep(50);
        }
    }

    /** Ends the process at once, like a power cut, and waits until it is gone. */
    void kill() throws InterruptedException {
        process.destroyForcibly();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            fail("process did not die within 30 s");
        }
    }

    boolean isAlive() {
        return process.isAlive();
    }

    String logTail() {
        try {
            List<String> lines = Files.readAllLines(log);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size()));
        } catch (IOException e) {
            return "(no log: " + e + ")";
        }
    }

    @Override
    public void close() throws InterruptedException {
        if (process.isAlive()) {
            kill();
        }
    }

    private void awaitHealthy(Duration limit) throws InterruptedException {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        HttpRequest health = HttpRequest.newBuilder(URI.create(baseUrl() + "/health"))
                .timeout(Duration.ofSeconds(5)).build();
        long deadline = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                fail("application exited during startup (exit " + process.exitValue() + "); log:\n" + logTail());
            }
            try {
                if (http.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException notYetListening) {
                // keep waiting
            }
            Thread.sleep(200);
        }
        fail("application not healthy within " + limit.toSeconds() + " s; log:\n" + logTail());
    }

    private static String classpath() throws IOException {
        Path file = Path.of("target", "test-classpath.txt");
        String dependencies = Files.exists(file)
                ? Files.readString(file).strip()
                : System.getProperty("java.class.path");  // e.g. when run from an IDE without Maven
        return String.join(java.io.File.pathSeparator,
                Path.of("target", "classes").toAbsolutePath().toString(),
                Path.of("target", "test-classes").toAbsolutePath().toString(),
                dependencies);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Quotes one argument for a Java @argfile: inside quotes, backslash escapes. */
    private static String quote(String arg) {
        return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
