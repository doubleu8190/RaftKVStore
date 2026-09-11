package cn.ttplatform.wh;

import cn.ttplatform.wh.config.ClientProperties;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Default blocking SDK backed by {@link DefaultRaftKVClient}. */
public final class DefaultBlockingRaftKVClient implements BlockingRaftKVClient {

    private final DefaultRaftKVClient delegate;

    public DefaultBlockingRaftKVClient() {
        this(new ClientProperties());
    }

    public DefaultBlockingRaftKVClient(ClientProperties properties) {
        this(new DefaultRaftKVClient(properties));
    }

    public DefaultBlockingRaftKVClient(DefaultRaftKVClient delegate) {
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
    public boolean set(String key, String value, long timeout, TimeUnit unit) {
        return delegate.setSync(key, value, timeout, unit);
    }

    @Override
    public String get(String key, long timeout, TimeUnit unit) {
        return delegate.getSync(key, timeout, unit);
    }

    @Override
    public ClusterInfo getClusterInfo(long timeout, TimeUnit unit) {
        return delegate.getClusterInfoSync(timeout, unit);
    }

    @Override
    public boolean addNode(String nodeId, String host, int port, int connectorPort,
                           long timeout, TimeUnit unit) {
        return delegate.addNodeSync(nodeId, host, port, connectorPort, timeout, unit);
    }

    @Override
    public boolean removeNode(String nodeId, long timeout, TimeUnit unit) {
        return delegate.removeNodeSync(nodeId, timeout, unit);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
