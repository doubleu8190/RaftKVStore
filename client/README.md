# RaftKVStore client SDK

`DefaultRaftKVClient` keeps the original combined API. Applications that want
an explicit API contract can use one of the two focused SDKs:

```java
try (BlockingRaftKVClient client = new DefaultBlockingRaftKVClient()) {
    client.connect();
    client.set("hello", "world", 5, TimeUnit.SECONDS);
    String value = client.get("hello", 5, TimeUnit.SECONDS);
}

try (AsyncRaftKVClient client = new DefaultAsyncRaftKVClient()) {
    client.connect();
    client.set("hello", "world")
        .thenCompose(ok -> client.get("hello"))
        .thenAccept(System.out::println);
}
```

## Cluster connection seeds

`ClientProperties` accepts `endpoints` (or `seeds`) as a semicolon-, comma-,
or whitespace-separated list of `host:port` values. The client tries them in
order and then follows the server's leader redirect.

```properties
host=127.0.0.1
port=6666
endpoints=127.0.0.1:6666;127.0.0.1:7777;127.0.0.1:8888
```

The same setting can be supplied with `-DENV_ENDPOINTS=...`.

## Performance scripts

Build and run the default single-node blocking benchmark:

```bash
./client/scripts/benchmark-single.sh --requests 100000 --concurrency 4
```

Run the three-node cluster benchmark using the non-blocking SDK:

```bash
./client/scripts/benchmark-cluster.sh --requests 100000 --concurrency 32
```

For custom scenarios call `benchmark.sh` directly. Useful options include
`--mode blocking|async`, `--endpoints`, `--read-ratio`, `--value-size`,
`--warmup`, and `--timeout-ms`. Results include success/failure counts,
throughput, and p50/p95/p99 latency.
