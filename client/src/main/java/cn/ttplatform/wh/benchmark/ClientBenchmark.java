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
 * Client 模块的轻量级性能测试入口。
 *
 * <p>压测过程直接调用公开的 Client SDK，因此统计范围覆盖完整链路：
 * 请求编码、网络传输、服务端处理、响应返回以及客户端解码。</p>
 *
 * <p>执行链路概览：</p>
 * <ol>
 *     <li>解析命令行参数，确定目标地址、请求数量、并发度和读写比例；</li>
 *     <li>创建客户端并连接单机地址或集群种子节点；</li>
 *     <li>执行预热请求，提前建立连接并降低 JIT 编译对正式结果的影响；</li>
 *     <li>根据模式执行阻塞或非阻塞压测；</li>
 *     <li>收集成功数、失败数、吞吐量以及 p50/p95/p99 延迟并输出。</li>
 * </ol>
 */
public final class ClientBenchmark {

    private ClientBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        // 第一步：解析命令行参数。--help 只打印帮助信息，不建立网络连接。
        BenchmarkOptions options = BenchmarkOptions.parse(args);
        if (options.help) {
            BenchmarkOptions.printUsage();
            return;
        }

        // 第二步：组装客户端配置。
        // 如果配置了 endpoints，客户端会按顺序尝试连接这些集群种子节点。
        ClientProperties properties = new ClientProperties();
        properties.setHost(options.host);
        properties.setPort(options.port);
        if (!options.endpoints.isEmpty()) {
            properties.setSeedEndpoints(options.endpoints);
        }

        // 第三步：创建被测客户端和压测工作线程池。
        // 工作线程数量由 --concurrency 控制；异步模式下线程只负责提交请求，
        // 请求完成后的统计由 Future 回调完成。
        DefaultRaftKVClient client = new DefaultRaftKVClient(properties);
        ExecutorService workers = Executors.newFixedThreadPool(options.concurrency,
                runnable -> {
                    Thread thread = new Thread(runnable, "raft-client-benchmark");
                    thread.setDaemon(true);
                    return thread;
                });
        try {
            // 第四步：连接服务端，并执行预热请求。
            client.connect();
            runWarmup(client, options);

            // 第五步：根据 --mode 选择压测链路。
            // blocking：工作线程提交一个请求后等待结果，再继续下一个请求；
            // async：工作线程提交请求后立即继续，结果通过 Future 回调统计。
            BenchmarkResult result = options.async
                    ? runAsync(client, options, workers)
                    : runBlocking(client, options, workers);

            // 第六步：对延迟样本排序并输出统计结果。
            result.print(options);
        } finally {
            // 无论压测成功还是异常，都要释放工作线程和 Netty 客户端资源。
            workers.shutdownNow();
            client.close();
        }
    }

    /**
     * 预热阶段只用于建立连接、触发必要的类加载和 JIT 编译。
     *
     * <p>预热失败不会中断正式压测，因为预热结果不纳入最终统计。</p>
     */
    private static void runWarmup(DefaultRaftKVClient client, BenchmarkOptions options) {
        for (int i = 0; i < options.warmup; i++) {
            try {
                // 使用与正式压测相同的读写比例和 key 生成规则，尽量模拟真实请求。
                if (isRead(i, options.readRatio)) {
                    client.getSync(keyFor(i, options), options.timeoutMs, TimeUnit.MILLISECONDS);
                } else {
                    client.setSync(keyFor(i, options), options.value, options.timeoutMs,
                            TimeUnit.MILLISECONDS);
                }
            } catch (ClientException ignored) {
                // 预热阶段的异常只记录为忽略，不影响正式压测开始。
            }
        }
    }

    /**
     * 执行阻塞模式压测。
     *
     * <p>多个工作线程通过 next 原子计数器领取请求编号，保证每个请求只执行一次。
     * 每个线程在 executeBlocking 中等待当前请求完成，所以并发度同时代表最大在途阻塞请求数。</p>
     */
    private static BenchmarkResult runBlocking(DefaultRaftKVClient client,
                                               BenchmarkOptions options,
                                               ExecutorService workers) throws Exception {
        // next：分配请求编号；done：等待所有工作线程结束。
        AtomicInteger next = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(options.concurrency);
        BenchmarkResult result = new BenchmarkResult(options.requests);
        long start = System.nanoTime();
        for (int worker = 0; worker < options.concurrency; worker++) {
            workers.submit(() -> {
                try {
                    int request;
                    while ((request = next.getAndIncrement()) < options.requests) {
                        // 延迟从请求发出前开始计时，到请求成功或失败为止。
                        long requestStart = System.nanoTime();
                        try {
                            executeBlocking(client, options, request);
                            result.success.increment();
                        } catch (RuntimeException e) {
                            // 超时、连接异常和服务端错误都计入失败请求。
                            result.failed.increment();
                        } finally {
                            // 无论结果如何，都记录该请求的完整耗时。
                            result.latenciesNanos.add(System.nanoTime() - requestStart);
                        }
                    }
                } finally {
                    // 当前工作线程不再领取请求后，通知主线程。
                    done.countDown();
                }
            });
        }
        // 阻塞模式需要等待所有工作线程完成，否则会提前输出不完整结果。
        if (!done.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)) {
            throw new ClientException("Benchmark did not finish before timeout");
        }
        result.elapsedNanos = System.nanoTime() - start;
        return result;
    }

    /**
     * 执行非阻塞模式压测。
     *
     * <p>工作线程只负责提交请求，不等待网络响应；ResponseFuture 完成时由回调更新
     * 成功/失败计数、延迟样本和 completed 闭锁。因此该模式可以产生更多在途请求，
     * 更适合观察客户端和服务端的吞吐上限。</p>
     */
    private static BenchmarkResult runAsync(DefaultRaftKVClient client,
                                            BenchmarkOptions options,
                                            ExecutorService workers) throws Exception {
        // submitted 等待所有提交线程完成；completed 等待所有请求收到响应或失败。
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
                        // 异步模式的请求耗时仍从提交前开始计时，覆盖整个 Future 生命周期。
                        long requestStart = System.nanoTime();
                        try {
                            ResponseFuture<?> future = executeAsync(client, options, request);
                            future.whenComplete((value, error) -> {
                                // 回调运行在线程完成请求的路径上，使用并发安全的统计结构。
                                if (error == null) {
                                    result.success.increment();
                                } else {
                                    result.failed.increment();
                                }
                                result.latenciesNanos.add(System.nanoTime() - requestStart);
                                completed.countDown();
                            });
                        } catch (RuntimeException e) {
                            // 请求尚未成功提交就抛出异常时，不会触发 Future 回调，
                            // 所以这里需要手动补充失败统计和 completed.countDown()。
                            result.failed.increment();
                            result.latenciesNanos.add(System.nanoTime() - requestStart);
                            completed.countDown();
                        }
                    }
                } finally {
                    // 当前工作线程完成请求提交后，通知主线程进入响应等待阶段。
                    submitted.countDown();
                }
            });
        }
        // 先确保所有请求都已提交，再等待所有已提交请求结束。
        if (!submitted.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)
                || !completed.await(options.totalWaitMs(), TimeUnit.MILLISECONDS)) {
            throw new ClientException("Benchmark did not finish before timeout");
        }
        result.elapsedNanos = System.nanoTime() - start;
        return result;
    }

    /**
     * 根据读比例执行一个阻塞请求。请求编号决定本次是 GET 还是 SET。
     */
    private static void executeBlocking(DefaultRaftKVClient client, BenchmarkOptions options,
                                        int request) {
        if (isRead(request, options.readRatio)) {
            client.getSync(keyFor(request, options), options.timeoutMs, TimeUnit.MILLISECONDS);
        } else {
            client.setSync(keyFor(request, options), options.value, options.timeoutMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 根据读比例提交一个非阻塞请求，并返回用于接收结果的 Future。
     */
    private static ResponseFuture<?> executeAsync(DefaultRaftKVClient client,
                                                  BenchmarkOptions options,
                                                  int request) {
        if (isRead(request, options.readRatio)) {
            return client.get(keyFor(request, options), options.timeoutMs);
        }
        return client.set(keyFor(request, options), options.value, options.timeoutMs);
    }

    /**
     * 将请求编号映射为读写操作。
     * 例如 readRatio=70 时，编号末两位为 0~69 的请求执行 GET，其余执行 SET。
     */
    private static boolean isRead(int request, int readRatio) {
        return (request % 100) < readRatio;
    }

    /**
     * 在有限 key 空间内循环复用 key，避免每个请求都创建全新 key，
     * 让压测更接近常见 KV 业务场景。
     */
    private static String keyFor(int request, BenchmarkOptions options) {
        return options.keyPrefix + (request % options.keySpace);
    }

    private static final class BenchmarkResult {

        // requests 是计划请求数；success/failed 记录最终结果；latenciesNanos 保存每个请求的延迟。
        private final int requests;
        private final LongAdder success = new LongAdder();
        private final LongAdder failed = new LongAdder();
        private final ConcurrentLinkedQueue<Long> latenciesNanos = new ConcurrentLinkedQueue<>();
        private long elapsedNanos;

        private BenchmarkResult(int requests) {
            this.requests = requests;
        }

        /**
         * 输出压测摘要。
         * 延迟百分位需要先对所有样本排序，因此这里会复制队列，避免修改并发采集容器。
         */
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

        /**
         * 按 nearest-rank 思路计算百分位延迟，并将纳秒转换为毫秒。
         */
        private static double percentileMs(List<Long> values, double percentile) {
            int index = Math.min(values.size() - 1,
                    (int) Math.ceil(percentile * values.size()) - 1);
            return values.get(Math.max(index, 0)) / 1_000_000.0;
        }
    }

    private static final class BenchmarkOptions {

        // 以下字段对应命令行参数，并提供适合本地快速验证的默认值。
        private String host = "127.0.0.1";
        private int port = 6666;
        private List<ClientEndpoint> endpoints = List.of();
        private int requests = 100_000;
        private int concurrency = 1;
        private int readRatio = 50;
        private int keySpace = 1_000;
        private int warmup = 500;
        private int valueSize = 128;
        private String keyPrefix = "benchmark-";
        private long timeoutMs = 5_000;
        private boolean async;
        private boolean help;

        /**
         * 解析命令行参数，并在解析结束后生成固定大小的 SET value。
         */
        private static BenchmarkOptions parse(String[] args) {
            BenchmarkOptions options = new BenchmarkOptions();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    // --mode 与 --async/--blocking 是等价的两种写法。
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

        // 由 --value-size 生成的 SET 请求内容，所有压测请求复用该内容。
        private String value;

        /**
         * 计算整个压测允许等待的最长时间，至少保留 30 秒，
         * 防止低并发或较大超时时间下主线程过早退出。
         */
        private long totalWaitMs() {
            return Math.max(30_000L, timeoutMs * 2 + 10_000L);
        }

        /**
         * 用于结果输出的目标地址描述。
         */
        private String targetDescription() {
            return endpoints.isEmpty() ? host + ":" + port : endpoints.toString();
        }

        /**
         * 将逗号、分号或空白分隔的 host:port 列表转换为连接种子列表。
         */
        private static List<ClientEndpoint> parseEndpoints(String value) {
            List<ClientEndpoint> result = new ArrayList<>();
            for (String endpoint : value.split("[;,\\s]+")) {
                if (!endpoint.isBlank()) {
                    result.add(ClientEndpoint.parse(endpoint));
                }
            }
            return result;
        }

        /**
         * 读取某个选项的下一个参数值，并检查参数是否存在。
         */
        private static String next(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            return args[index];
        }

        /**
         * 解析必须大于等于 1 的整数参数。
         */
        private static int positiveInt(String value, String option) {
            return boundedInt(value, option, 1, Integer.MAX_VALUE);
        }

        /**
         * 解析允许为 0 的整数参数，例如 warmup 和 value-size。
         */
        private static int nonNegativeInt(String value, String option) {
            return boundedInt(value, option, 0, Integer.MAX_VALUE);
        }

        /**
         * 解析指定范围内的整数参数，并将格式错误转换为可读异常。
         */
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

        /**
         * 解析必须大于 0 的长整数参数，例如请求超时时间。
         */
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

        /**
         * 打印所有支持的压测参数和默认值。
         */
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
