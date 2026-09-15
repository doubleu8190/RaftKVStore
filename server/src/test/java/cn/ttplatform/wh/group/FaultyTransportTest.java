package cn.ttplatform.wh.group;

import static org.junit.Assert.assertEquals;

import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.cmd.GetClusterInfoCommand;
import cn.ttplatform.wh.support.Message;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class FaultyTransportTest {

    @Test
    public void shouldApplyPartitionToCommandAndMessageTraffic() {
        AtomicInteger commandCalls = new AtomicInteger();
        AtomicInteger messageCalls = new AtomicInteger();
        NodeTransport delegate = new NodeTransport() {
            @Override
            public void send(Message message, EndpointMetaData metaData) {
                messageCalls.incrementAndGet();
            }

            @Override
            public void send(Command command, EndpointMetaData metaData) {
                commandCalls.incrementAndGet();
            }
        };
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FaultyTransport transport = new FaultyTransport("A", delegate, scheduler);
        try {
            transport.partition(java.util.Set.of("A"), java.util.Set.of("B"));
            EndpointMetaData b = new EndpointMetaData("B,127.0.0.1,1,2");
            EndpointMetaData c = new EndpointMetaData("C,127.0.0.1,3,4");
            Command command = GetClusterInfoCommand.builder().id("command").build();
            TestMessage message = new TestMessage("A", 7);

            transport.send(command, b);
            transport.send(message, b);
            assertEquals(0, commandCalls.get());
            assertEquals(0, messageCalls.get());

            transport.send(command, c);
            transport.send(message, c);
            assertEquals(1, commandCalls.get());
            assertEquals(1, messageCalls.get());

            transport.healAll();
            transport.send(command, b);
            transport.send(message, b);
            assertEquals(2, commandCalls.get());
            assertEquals(2, messageCalls.get());
        } finally {
            transport.close();
        }
    }

    @Test
    public void shouldDropOnlyTheNextMatchingMessage() {
        AtomicInteger messageCalls = new AtomicInteger();
        NodeTransport delegate = new NodeTransport() {
            @Override
            public void send(Message message, EndpointMetaData metaData) {
                messageCalls.incrementAndGet();
            }

            @Override
            public void send(Command command, EndpointMetaData metaData) {
                // not used by this test
            }
        };
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FaultyTransport transport = new FaultyTransport("A", delegate, scheduler);
        try {
            EndpointMetaData b = new EndpointMetaData("B,127.0.0.1,1,2");
            TestMessage message = new TestMessage("A", 7);
            transport.dropNextMessage("A", "B", 7);

            transport.send(message, b);
            transport.send(message, b);

            assertEquals(1, messageCalls.get());
        } finally {
            transport.close();
        }
    }

    private static final class TestMessage implements Message {

        private final String sourceId;
        private final int type;

        private TestMessage(String sourceId, int type) {
            this.sourceId = sourceId;
            this.type = type;
        }

        @Override
        public String getSourceId() {
            return sourceId;
        }

        @Override
        public int getType() {
            return type;
        }
    }
}
