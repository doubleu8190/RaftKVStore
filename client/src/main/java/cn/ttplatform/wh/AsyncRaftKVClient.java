package cn.ttplatform.wh;

import cn.ttplatform.wh.support.ResponseFuture;
import java.io.Closeable;

/**
 * Non-blocking client SDK. Methods submit a request and return immediately.
 */
public interface AsyncRaftKVClient extends Closeable {

    void connect();

    void connect(String host, int port);

    boolean isConnected();

    ResponseFuture<Boolean> set(String key, String value);

    ResponseFuture<Boolean> set(String key, String value, long timeoutMs);

    ResponseFuture<String> get(String key);

    ResponseFuture<String> get(String key, long timeoutMs);

    ResponseFuture<ClusterInfo> getClusterInfo();

    ResponseFuture<ClusterInfo> getClusterInfo(long timeoutMs);

    ResponseFuture<Boolean> addNode(String nodeId, String host, int port, int connectorPort);

    ResponseFuture<Boolean> addNode(String nodeId, String host, int port, int connectorPort,
                                    long timeoutMs);

    ResponseFuture<Boolean> removeNode(String nodeId);

    ResponseFuture<Boolean> removeNode(String nodeId, long timeoutMs);

    @Override
    void close();
}
