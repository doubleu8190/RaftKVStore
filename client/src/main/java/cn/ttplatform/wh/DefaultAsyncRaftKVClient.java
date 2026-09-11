package cn.ttplatform.wh;

import cn.ttplatform.wh.config.ClientProperties;
import cn.ttplatform.wh.support.ResponseFuture;
import java.util.Objects;

/** Default non-blocking SDK backed by {@link DefaultRaftKVClient}. */
public final class DefaultAsyncRaftKVClient implements AsyncRaftKVClient {

    private final DefaultRaftKVClient delegate;

    public DefaultAsyncRaftKVClient() {
        this(new ClientProperties());
    }

    public DefaultAsyncRaftKVClient(ClientProperties properties) {
        this(new DefaultRaftKVClient(properties));
    }

    public DefaultAsyncRaftKVClient(DefaultRaftKVClient delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public void connect() {
        delegate.connect();
    }

    @Override
    public void connect(String host, int port) {
        delegate.connect(host, port);
    }

    @Override
    public boolean isConnected() {
        return delegate.isConnected();
    }

    @Override
    public ResponseFuture<Boolean> set(String key, String value) {
        return delegate.set(key, value);
    }

    @Override
    public ResponseFuture<Boolean> set(String key, String value, long timeoutMs) {
        return delegate.set(key, value, timeoutMs);
    }

    @Override
    public ResponseFuture<String> get(String key) {
        return delegate.get(key);
    }

    @Override
    public ResponseFuture<String> get(String key, long timeoutMs) {
        return delegate.get(key, timeoutMs);
    }

    @Override
    public ResponseFuture<ClusterInfo> getClusterInfo() {
        return delegate.getClusterInfo();
    }

    @Override
    public ResponseFuture<ClusterInfo> getClusterInfo(long timeoutMs) {
        return delegate.getClusterInfo(timeoutMs);
    }

    @Override
    public ResponseFuture<Boolean> addNode(String nodeId, String host, int port,
                                           int connectorPort) {
        return delegate.addNode(nodeId, host, port, connectorPort);
    }

    @Override
    public ResponseFuture<Boolean> addNode(String nodeId, String host, int port,
                                           int connectorPort, long timeoutMs) {
        return delegate.addNode(nodeId, host, port, connectorPort, timeoutMs);
    }

    @Override
    public ResponseFuture<Boolean> removeNode(String nodeId) {
        return delegate.removeNode(nodeId);
    }

    @Override
    public ResponseFuture<Boolean> removeNode(String nodeId, long timeoutMs) {
        return delegate.removeNode(nodeId, timeoutMs);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
