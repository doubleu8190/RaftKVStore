package cn.ttplatform.wh.benchmark;

import cn.ttplatform.wh.ClientEndpoint;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.config.ClientProperties;
import cn.ttplatform.wh.support.ClientException;
import cn.ttplatform.wh.support.ResponseFuture;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Small dependency-free performance driver for the client module.
 *
 * It intentionally uses the public SDK API, so the numbers cover the complete
 * client path (encoding, network, server response and decoding).
 */
public final class ClientBenchmark {

    private ClientBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        BenchmarkOptions options = BenchmarkOptions.parse(args);
        if (options.help) {
            BenchmarkOptions.printUsage();
            return;
        }

        ClientProperties properties = new ClientProperties();
        properties.setHost(options.host);
        properties.setPort(options.port);
        if (!options.endpoints.isEmpty()) {
            properties.setSeedEndpoints(options.endpoints);
        }

        DefaultRaftKVClient client = new DefaultRaftKVClient(properties);
        ExecutorService workers = Executors.newFixedThreadPool(options.concurrency,
            runnable -> {
                Thread thread = new Thread(runnable, "raft-client-benchmark");
                thread.setDaemon(true);
                return thread;
            });
        try {
            client.connect();
            runWarmup(client, options);
            BenchmarkResult result = options.async
                ? runAsync(client, options, workers)
                : runBlocking(client, options, workers);
            result.print(options);
        } finally {
            workers.shutdownNow();
            client.close();
        }
    }

    private static void runWarmup(DefaultRaftKVClient client, BenchmarkOptions options) {
        for (int i = 0; i < options.warmup; i++) {
            try {
                if (isRead(i, options.readRatio)) {
                    client.getSync(keyFor(i, options), options.timeoutMs, TimeUnit.MILLISECONDS);
                } else {
                    client.setSync(keyFor(i, options), options.value, options.timeoutMs,
                        TimeUnit.MILLISECONDS);
                }
            } catch (ClientException ignored) {
                // Warmup is only for connection/JIT stabilization.
            }
        }
    }

    private static BenchmarkResult runBlocking(DefaultRaftKVClient client,
                                                BenchmarkOptions options,
                                                ExecutorService workers) throws Exception {
        AtomicInteger next = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(options.concurrency);
        BenchmarkResult result = new BenchmarkResult(options.requests);
        long start = System.nanoTime();
        for (int worker = 0; worker < options.concurrency; worker++) {
            workers.submit(() -> {
                try {
                    int request;
                    while ((request = next.getAndIncrement()) < options.requests) {
                        long requestStart = System.nanoTime();
                        try {
                            executeBlocking(client, options, request);
                            result.success.increment();
                        } catch (RuntimeException e) {
                            result.failed.increment();
                        } finally {
                            result.latenciesNanos.add(System.nanoTime() - requestStart);
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        if (!done.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)) {
            throw new ClientException("Benchmark did not finish before timeout");
        }
        result.elapsedNanos = System.nanoTime() - start;
        return result;
    }

    private static BenchmarkResult runAsync(DefaultRaftKVClient client,
                                             BenchmarkOptions options,
                                             ExecutorService workers) throws Exception {
        AtomicInteger next = new AtomicInteger();
        CountDownLatch submitted = new CountDownLatch(options.concurrency);
        CountDownLatch completed = new CountDownLatch(options.requests);
        BenchmarkResult result = new BenchmarkResult(options.requests);
        long start = System.nanoTime();
        for (int worker = 0; worker < options.concurrency; worker++) {
            workers.submit(() -> {
                try {
                    int request;
                    while ((request = next.getAndIncrement()) < options.requests) {
                        long requestStart = System.nanoTime();
                        try {
                            ResponseFuture<?> future = executeAsync(client, options, request);
                            future.whenComplete((value, error) -> {
                                if (error == null) {
                                    result.success.increment();
                                } else {
                                    result.failed.increment();
                                }
                                result.latenciesNanos.add(System.nanoTime() - requestStart);
                                completed.countDown();
                            });
                        } catch (RuntimeException e) {
                            result.failed.increment();
                            result.latenciesNanos.add(System.nanoTime() - requestStart);
                            completed.countDown();
                        }
                    }
                } finally {
                    submitted.countDown();
                }
            });
        }
        if (!submitted.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)
            || !completed.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)) {
            throw new ClientException("Benchmark did not finish before timeout");
        }
        result.elapsedNanos = System.nanoTime() - start;
        return result;
    }

    private static void executeBlocking(DefaultRaftKVClient client, BenchmarkOptions options,
                                        int request) {
        if (isRead(request, options.readRatio)) {
            client.getSync(keyFor(request, options), options.timeoutMs, TimeUnit.MILLISECONDS);
        } else {
            client.setSync(keyFor(request, options), options.value, options.timeoutMs,
                TimeUnit.MILLISECONDS);
        }
    }

    private static ResponseFuture<?> executeAsync(DefaultRaftKVClient client,
                                                  BenchmarkOptions options,
                                                  int request) {
        if (isRead(request, options.readRatio)) {
            return client.get(keyFor(request, options), options.timeoutMs);
        }
        return client.set(keyFor(request, options), options.value, options.timeoutMs);
    }

    private static boolean isRead(int request, int readRatio) {
        return (request % 100) < readRatio;
    }

    private static String keyFor(int request, BenchmarkOptions options) {
        return options.keyPrefix + (request % options.keySpace);
    }

    private static final class BenchmarkResult {

        private final int requests;
        private final LongAdder success = new LongAdder();
        private final LongAdder failed = new LongAdder();
        private final ConcurrentLinkedQueue<Long> latenciesNanos = new ConcurrentLinkedQueue<>();
        private long elapsedNanos;

        private BenchmarkResult(int requests) {
            this.requests = requests;
        }

        private void print(BenchmarkOptions options) {
            List<Long> sorted = new ArrayList<>(latenciesNanos);
            Collections.sort(sorted);
            double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
            long completed = success.sum() + failed.sum();
            System.out.println("=== RaftKVStore client benchmark ===");
            System.out.println("mode=" + (options.async ? "non-blocking" : "blocking")
                + ", target=" + options.targetDescription()
                + ", requests=" + requests
                + ", concurrency=" + options.concurrency
                + ", readRatio=" + options.readRatio + "%");
            System.out.printf(Locale.ROOT, "completed=%d, success=%d, failed=%d, elapsed=%.3fs%n",
                completed, success.sum(), failed.sum(), elapsedSeconds);
            System.out.printf(Locale.ROOT, "throughput=%.2f req/s%n",
                completed / Math.max(elapsedSeconds, 0.000001));
            if (!sorted.isEmpty()) {
                System.out.printf(Locale.ROOT, "latency p50=%.2fms, p95=%.2fms, p99=%.2fms%n",
                    percentileMs(sorted, 0.50), percentileMs(sorted, 0.95),
                    percentileMs(sorted, 0.99));
            }
        }

        private static double percentileMs(List<Long> values, double percentile) {
            int index = Math.min(values.size() - 1,
                (int) Math.ceil(percentile * values.size()) - 1);
            return values.get(Math.max(index, 0)) / 1_000_000.0;
        }
    }

    private static final class BenchmarkOptions {

        private String host = "127.0.0.1";
        private int port = 6666;
        private List<ClientEndpoint> endpoints = List.of();
        private int requests = 10_000;
        private int concurrency = 1;
        private int readRatio = 50;
        private int keySpace = 1_000;
        private int warmup = 500;
        private int valueSize = 128;
        private String keyPrefix = "benchmark-";
        private long timeoutMs = 5_000;
        private boolean async;
        private boolean help;

        private static BenchmarkOptions parse(String[] args) {
            BenchmarkOptions options = new BenchmarkOptions();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> options.help = true;
                    case "--mode" -> options.async = "async".equalsIgnoreCase(next(args, ++i, arg));
                    case "--async" -> options.async = true;
                    case "--blocking" -> options.async = false;
                    case "--host" -> options.host = next(args, ++i, arg);
                    case "--port" -> options.port = positiveInt(next(args, ++i, arg), arg);
                    case "--endpoints" -> options.endpoints = parseEndpoints(next(args, ++i, arg));
                    case "--requests" -> options.requests = positiveInt(next(args, ++i, arg), arg);
                    case "--concurrency" -> options.concurrency = positiveInt(next(args, ++i, arg), arg);
                    case "--read-ratio" -> options.readRatio = boundedInt(next(args, ++i, arg), arg, 0, 100);
                    case "--key-space" -> options.keySpace = positiveInt(next(args, ++i, arg), arg);
                    case "--warmup" -> options.warmup = nonNegativeInt(next(args, ++i, arg), arg);
                    case "--value-size" -> options.valueSize = nonNegativeInt(next(args, ++i, arg), arg);
                    case "--key-prefix" -> options.keyPrefix = next(args, ++i, arg);
                    case "--timeout-ms" -> options.timeoutMs = positiveLong(next(args, ++i, arg), arg);
                    default -> throw new IllegalArgumentException("Unknown option: " + arg);
                }
            }
            options.value = "v".repeat(options.valueSize);
            return options;
        }

        private String value;

        private long totalWaitMs() {
            return Math.max(30_000L, timeoutMs * 2 + 10_000L);
        }

        private String targetDescription() {
            return endpoints.isEmpty() ? host + ":" + port : endpoints.toString();
        }

        private static List<ClientEndpoint> parseEndpoints(String value) {
            List<ClientEndpoint> result = new ArrayList<>();
            for (String endpoint : value.split("[;,\\s]+")) {
                if (!endpoint.isBlank()) {
                    result.add(ClientEndpoint.parse(endpoint));
                }
            }
            return result;
        }

        private static String next(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            return args[index];
        }

        private static int positiveInt(String value, String option) {
            return boundedInt(value, option, 1, Integer.MAX_VALUE);
        }

        private static int nonNegativeInt(String value, String option) {
            return boundedInt(value, option, 0, Integer.MAX_VALUE);
        }

        private static int boundedInt(String value, String option, int min, int max) {
            try {
                int parsed = Integer.parseInt(value);
                if (parsed < min || parsed > max) {
                    throw new IllegalArgumentException(option + " must be between " + min + " and " + max);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid integer for " + option + ": " + value, e);
            }
        }

        private static long positiveLong(String value, String option) {
            try {
                long parsed = Long.parseLong(value);
                if (parsed < 1) {
                    throw new IllegalArgumentException(option + " must be positive");
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid number for " + option + ": " + value, e);
            }
        }

        private static void printUsage() {
            System.out.println("Usage: ClientBenchmark [options]");
            System.out.println("  --mode blocking|async   client mode (default: blocking)");
            System.out.println("  --host HOST --port PORT single endpoint (default: 127.0.0.1:6666)");
            System.out.println("  --endpoints HOST:PORT;HOST:PORT cluster connection seeds");
            System.out.println("  --requests N             measured requests (default: 10000)");
            System.out.println("  --concurrency N          worker count (default: 1)");
            System.out.println("  --read-ratio 0..100      percentage of GET operations (default: 50)");
            System.out.println("  --key-space N             number of keys to reuse (default: 1000)");
            System.out.println("  --warmup N                warmup requests (default: 500)");
            System.out.println("  --value-size N            SET value size in bytes/chars (default: 128)");
            System.out.println("  --timeout-ms N            per-request timeout (default: 5000)");
            System.out.println("  --async / --blocking      shortcuts for --mode");
        }
    }
}
