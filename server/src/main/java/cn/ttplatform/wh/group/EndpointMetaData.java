package cn.ttplatform.wh.group;

import io.protostuff.Exclude;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * @author Wang Hao
 * @date 2021/4/21 13:30
 */
@Data
@AllArgsConstructor
public class EndpointMetaData {

    public static final int MAX_NODE_ID_BYTES = 120;
    private static final int SEGMENT_NUM = 4;
    private static final int NODE_ID_INDEX = 0;
    private static final int HOST_INDEX = 1;
    private static final int COMMAND_PORT_INDEX = 2;
    private static final int CONNECTOR_PORT_INDEX = 3;
    private final String nodeId;
    private final int commandPort;
    private final int connectorPort;
    private final String host;
    @Exclude
    private volatile InetSocketAddress connectorAddress;
    @Exclude
    private volatile InetSocketAddress commandAddress;

    public EndpointMetaData(String metaData) {
        if (metaData == null) {
            throw new IllegalArgumentException("node info must not be null");
        }
        String[] segments = metaData.split(",", -1);
        if (segments.length != SEGMENT_NUM) {
            throw new IllegalArgumentException("illegal node info [" + metaData + "]");
        }
        nodeId = segments[NODE_ID_INDEX];
        validateNodeId(nodeId);
        host = segments[HOST_INDEX];
        validateHost(host);
        try {
            commandPort = Integer.parseInt(segments[COMMAND_PORT_INDEX]);
            connectorPort = Integer.parseInt(segments[CONNECTOR_PORT_INDEX]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("illegal port in node info [" + metaData + "]");
        }
        validatePort(commandPort, "commandPort");
        validatePort(connectorPort, "connectorPort");
    }

    public static void validateNodeId(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be blank");
        }
        if (nodeId.indexOf(',') >= 0) {
            throw new IllegalArgumentException("nodeId must not contain comma: [" + nodeId + "]");
        }
        for (int index = 0; index < nodeId.length(); index++) {
            char candidate = nodeId.charAt(index);
            if (Character.isWhitespace(candidate) || Character.isSpaceChar(candidate)) {
                throw new IllegalArgumentException("nodeId must not contain whitespace: [" + nodeId + "]");
            }
        }
        if (nodeId.getBytes(StandardCharsets.UTF_8).length > MAX_NODE_ID_BYTES) {
            throw new IllegalArgumentException(
                "nodeId must not exceed " + MAX_NODE_ID_BYTES + " UTF-8 bytes: [" + nodeId + "]");
        }
    }

    public static void validateHost(String host) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (host.indexOf(',') >= 0) {
            throw new IllegalArgumentException("host must not contain comma: [" + host + "]");
        }
        for (int index = 0; index < host.length(); index++) {
            char candidate = host.charAt(index);
            if (Character.isWhitespace(candidate) || Character.isSpaceChar(candidate)) {
                throw new IllegalArgumentException("host must not contain whitespace: [" + host + "]");
            }
        }
    }

    public static void validatePort(int port, String name) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(name + " must be between 1 and 65535, got " + port);
        }
    }

    public InetSocketAddress getCommandAddress() {
        if (commandAddress==null){
            synchronized (EndpointMetaData.class){
                if (commandAddress==null){
                    commandAddress = new InetSocketAddress(host, commandPort);
                }
            }
        }
        return commandAddress;
    }

    public InetSocketAddress getConnectorAddress() {
        if (connectorAddress==null){
            synchronized (EndpointMetaData.class){
                if (connectorAddress==null){
                    connectorAddress = new InetSocketAddress(host, connectorPort);
                }
            }
        }
        return connectorAddress;
    }

    @Override
    public String toString() {
        return nodeId + "," + host + "," + commandPort + "," + connectorPort;
    }
}
