package cn.ttplatform.wh;

import java.io.Closeable;
import java.util.concurrent.TimeUnit;

/**
 * Blocking client SDK. Every operation waits for the server response.
 */
public interface BlockingRaftKVClient extends Closeable {

    void connect();

    void connect(String host, int port);

    boolean isConnected();

    boolean set(String key, String value, long timeout, TimeUnit unit);

    String get(String key, long timeout, TimeUnit unit);

    ClusterInfo getClusterInfo(long timeout, TimeUnit unit);

    boolean addNode(String nodeId, String host, int port, int connectorPort,
                    long timeout, TimeUnit unit);

    boolean removeNode(String nodeId, long timeout, TimeUnit unit);

    @Override
    void close();
}
