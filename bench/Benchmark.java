import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Payments per second and latency of POST /payments against a running LedgerGuard, over real HTTP.
 *
 * <p>A single-file program: {@code java bench/Benchmark.java [options]} (JDK 25, nothing to build). bench/run.ps1
 * runs it twice, with the risk service up and with it killed, and writes bench/results.json.
 *
 * <p>Closed loop: {@code --clients} virtual threads, each with its own funded sender, send one payment at a time
 * (Rs 100 to Rs 5,000, to one of 50 receivers) and send the next as soon as the response arrives. The first
 * {@code --warmup} seconds are not counted. Latency is the client's: request sent to response read.
 *
 * <pre>
 * --base-url http://127.0.0.1:8081   the app
 * --scenario name                    a label for the results
 * --clients 16 --duration 30 --warmup 5
 * --out file.json                    also write the result as JSON
 * </pre>
 */
public class Benchmark {

    private static final Pattern STATUS = Pattern.compile("\"status\":\"([A-Z_]+)\"");
    private static final Pattern DECIDED_BY = Pattern.compile("\"decidedBy\":\"([A-Z_]+)\"");
    private static final Pattern FALLBACK = Pattern.compile("\"fallbackReason\":\"([A-Z_]+)\"");
    private static final Pattern ID = Pattern.compile("\"id\":(\\d+)");
    private static final Pattern CLEAN = Pattern.compile("\"clean\":(true|false)");
    private static final long SENDER_FUNDING = 100_000_000L;   // Rs 10,00,000
    private static final long TOP_UP_BELOW = 20_000_000L;      // Rs 2,00,000

    public static void main(String[] args) throws Exception {
        if (args.length % 2 != 0 || Arrays.asList(args).contains("--help")) {
            System.out.println("""
                    java bench/Benchmark.java [--base-url http://127.0.0.1:8081] [--scenario name] [--clients 16]
                                              [--duration 30] [--warmup 5] [--out file.json]
                    Closed-loop POST /payments benchmark against a running LedgerGuard; see the header comment.""");
            System.exit(args.length % 2 != 0 && !Arrays.asList(args).contains("--help") ? 2 : 0);
        }
        Map<String, String> options = new TreeMap<>(Map.of("base-url", "http://127.0.0.1:8081", "scenario", "run",
                "clients", "16", "duration", "30", "warmup", "5"));
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("expected --option value, got " + args[i]);
            }
            options.put(args[i].substring(2), args[i + 1]);
        }
        String base = options.get("base-url");
        int clients = Integer.parseInt(options.get("clients"));
        int duration = Integer.parseInt(options.get("duration"));
        int warmup = Integer.parseInt(options.get("warmup"));

        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        Api api = new Api(http, base);
        String run = UUID.randomUUID().toString().substring(0, 8);

        // Setup: one sender per client (so clients do not queue on each other's locks), 50 receivers.
        long[] receivers = new long[50];
        for (int i = 0; i < receivers.length; i++) {
            receivers[i] = api.account("bench-" + run + "-receiver-" + i, 100_000);
        }
        // Rs 10 lakh each, topped up (untimed) below Rs 2 lakh. Not more: the model reviews a sizeable share of
        // everyday payments from balances far above PaySim's (Rs 1 crore and up), and both scenarios must run
        // the same workload: payments the model and the fallback rules both allow.
        long[] senders = new long[clients];
        for (int i = 0; i < clients; i++) {
            senders[i] = api.account("bench-" + run + "-sender-" + i, SENDER_FUNDING);
        }

        System.out.printf("%s: %d clients, %d s warm-up, %d s measured, %s%n", options.get("scenario"), clients,
                warmup, duration, base);
        AtomicBoolean stop = new AtomicBoolean();
        long measureFrom = System.nanoTime() + Duration.ofSeconds(warmup).toNanos();
        long measureTo = measureFrom + Duration.ofSeconds(duration).toNanos();
        List<Recorder> recorders = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            Recorder recorder = new Recorder();
            recorders.add(recorder);
            long sender = senders[i];
            threads.add(Thread.ofVirtual().start(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                long balance = SENDER_FUNDING;   // only this client pays from this sender
                while (!stop.get()) {
                    if (balance < TOP_UP_BELOW) {
                        try {
                            api.fund(sender, SENDER_FUNDING);
                        } catch (IOException e) {
                            recorder.setupErrors++;
                            continue;
                        } catch (InterruptedException e) {
                            return;
                        }
                        balance += SENDER_FUNDING;
                    }
                    long receiver = receivers[random.nextInt(receivers.length)];
                    long amount = random.nextLong(100, 5_001) * 100;
                    String body = "{\"fromAccountId\":" + sender + ",\"toAccountId\":" + receiver
                            + ",\"amountPaise\":" + amount + "}";
                    long started = System.nanoTime();
                    int status;
                    String response;
                    try {
                        HttpResponse<String> r = api.post("/payments", body, UUID.randomUUID().toString());
                        status = r.statusCode();
                        response = r.body();
                    } catch (IOException e) {
                        status = -1;
                        response = e.toString();
                    } catch (InterruptedException e) {
                        return;
                    }
                    long ended = System.nanoTime();
                    if (status == 201 && (response.contains("\"status\":\"POSTED\"")
                            || response.contains("\"status\":\"REVIEW\""))) {
                        balance -= amount;
                    }
                    if (started >= measureFrom && ended <= measureTo) {
                        recorder.record(ended - started, status, response);
                    }
                }
            }));
        }
        while (System.nanoTime() < measureTo) {
            Thread.sleep(Math.max(1, Math.min(1000, (measureTo - System.nanoTime()) / 1_000_000)));
        }
        stop.set(true);
        for (Thread t : threads) {
            t.join();
        }

        long count = recorders.stream().mapToLong(r -> r.count).sum();
        long[] latencies = new long[(int) count];
        int at = 0;
        Map<String, Long> outcomes = new TreeMap<>();
        long non201 = 0;
        long topUpErrors = 0;
        for (Recorder r : recorders) {
            System.arraycopy(r.latencies, 0, latencies, at, r.count);
            at += r.count;
            r.outcomes.forEach((k, v) -> outcomes.merge(k, v, Long::sum));
            non201 += r.non201;
            topUpErrors += r.setupErrors;
        }
        Arrays.sort(latencies);
        String reconciliation = api.get("/admin/reconciliation");
        Matcher clean = CLEAN.matcher(reconciliation);
        boolean reconciled = clean.find() && clean.group(1).equals("true");

        double perSecond = count / (double) duration;
        String json = String.format(java.util.Locale.ROOT, """
                {
                  "scenario": "%s",
                  "at": "%s",
                  "clients": %d,
                  "warmupSeconds": %d,
                  "measuredSeconds": %d,
                  "payments": %d,
                  "paymentsPerSecond": %.1f,
                  "latencyMs": {"p50": %.2f, "p95": %.2f, "p99": %.2f, "max": %.2f},
                  "outcomes": %s,
                  "non201": %d,
                  "topUpErrors": %d,
                  "reconciliationClean": %s,
                  "machine": {"os": "%s", "cpus": %d, "java": "%s"}
                }
                """, options.get("scenario"), Instant.now(), clients, warmup, duration, count, perSecond,
                ms(percentile(latencies, 50)), ms(percentile(latencies, 95)), ms(percentile(latencies, 99)),
                ms(latencies.length == 0 ? 0 : latencies[latencies.length - 1]), toJson(outcomes), non201, topUpErrors, reconciled,
                System.getProperty("os.name"), Runtime.getRuntime().availableProcessors(),
                System.getProperty("java.version"));

        System.out.printf(java.util.Locale.ROOT,
                "%s: %d payments in %d s = %.1f/s | latency ms p50 %.2f p95 %.2f p99 %.2f max %.2f | non-201 %d"
                        + " | reconciliation clean %s%n  outcomes %s%n",
                options.get("scenario"), count, duration, perSecond, ms(percentile(latencies, 50)),
                ms(percentile(latencies, 95)), ms(percentile(latencies, 99)),
                ms(latencies.length == 0 ? 0 : latencies[latencies.length - 1]), non201, reconciled, outcomes);
        if (options.containsKey("out")) {
            Path out = Path.of(options.get("out"));
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.writeString(out, json, StandardCharsets.UTF_8);
        }
        if (non201 > 0 || topUpErrors > 0 || !reconciled) {
            System.exit(1);
        }
    }

    /** Nearest-rank percentile of sorted values. */
    private static long percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return sorted[Math.max(0, rank - 1)];
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static String toJson(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder("{");
        map.forEach((k, v) -> sb.append(sb.length() > 1 ? ", " : "").append('"').append(k).append("\": ").append(v));
        return sb.append('}').toString();
    }

    /** One client's measurements; only its own thread writes it. */
    private static final class Recorder {
        long[] latencies = new long[1 << 14];
        int count;
        long non201;
        long setupErrors;
        final Map<String, Long> outcomes = new TreeMap<>();

        void record(long nanos, int status, String body) {
            if (count == latencies.length) {
                latencies = Arrays.copyOf(latencies, count * 2);
            }
            latencies[count++] = nanos;
            String key;
            if (status != 201) {
                non201++;
                key = "HTTP " + status;
            } else {
                key = first(STATUS, body) + " " + first(DECIDED_BY, body);
                String reason = first(FALLBACK, body);
                if (reason != null) {
                    key += " " + reason;
                }
            }
            outcomes.merge(key, 1L, Long::sum);
        }

        private static String first(Pattern pattern, String text) {
            Matcher m = pattern.matcher(text);
            return m.find() ? m.group(1) : null;
        }
    }

    private record Api(HttpClient http, String base) {

        HttpResponse<String> post(String path, String body, String key) throws IOException, InterruptedException {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        String get(String path) throws IOException, InterruptedException {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60)).GET()
                    .build(), HttpResponse.BodyHandlers.ofString()).body();
        }

        long account(String name, long funded) throws IOException, InterruptedException {
            HttpResponse<String> created = post("/accounts", "{\"name\":\"" + name + "\"}", null);
            if (created.statusCode() != 201) {
                throw new IllegalStateException("POST /accounts: " + created.statusCode() + " " + created.body());
            }
            Matcher id = ID.matcher(created.body());
            if (!id.find()) {
                throw new IllegalStateException("no id in " + created.body());
            }
            long account = Long.parseLong(id.group(1));
            fund(account, funded);
            return account;
        }

        void fund(long account, long paise) throws IOException, InterruptedException {
            HttpResponse<String> fund = post("/accounts/" + account + "/fund", "{\"amountPaise\":" + paise + "}", null);
            if (fund.statusCode() != 200) {
                throw new IOException("fund: " + fund.statusCode() + " " + fund.body());
            }
        }
    }
}
