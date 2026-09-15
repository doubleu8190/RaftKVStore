package cn.ttplatform.wh.group;

import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.support.Message;

/**
 * Abstraction for sending messages and commands to another endpoint.
 *
 * <p>The production implementation is {@link Connector}. Tests can replace this
 * interface to inject network faults without changing Raft handlers.</p>
 */
public interface NodeTransport {

    void send(Message message, EndpointMetaData metaData);

    void send(Command command, EndpointMetaData metaData);
}
