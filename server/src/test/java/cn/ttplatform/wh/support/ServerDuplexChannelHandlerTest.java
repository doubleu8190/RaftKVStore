package cn.ttplatform.wh.support;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.config.ServerProperties;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelOption;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class ServerDuplexChannelHandlerTest {

    @Test
    public void shouldFlushDirectlyWhenTcpNoDelayEnabled() {
        ServerProperties properties = new ServerProperties();
        properties.setTcpNoDelay(true);
        EmbeddedChannel channel = new FlushTestChannel(handler(properties));
        try {
            channel.pipeline().write(Unpooled.copiedBuffer("response", StandardCharsets.UTF_8));
            channel.runPendingTasks();
            assertNull(channel.readOutbound());

            channel.pipeline().flush();
            channel.runPendingTasks();

            ByteBuf outbound = channel.readOutbound();
            assertNotNull(outbound);
            assertEquals("response", outbound.toString(StandardCharsets.UTF_8));
            outbound.release();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldKeepLazyFlushStrategyWhenTcpNoDelayDisabled() {
        ServerProperties properties = new ServerProperties();
        properties.setTcpNoDelay(false);
        properties.setLazyFlushInterval(60_000L);
        properties.setLazyFlushThreshold(0.5D);
        EmbeddedChannel channel = new FlushTestChannel(handler(properties));
        try {
            channel.pipeline().write(Unpooled.buffer(1024).writeZero(1024));
            channel.runPendingTasks();
            channel.pipeline().flush();
            channel.runPendingTasks();

            ByteBuf first = channel.readOutbound();
            assertNotNull(first);
            assertEquals(1024, first.readableBytes());
            first.release();

            channel.pipeline().write(Unpooled.buffer(16).writeZero(16));
            channel.runPendingTasks();
            channel.pipeline().flush();
            channel.runPendingTasks();

            assertNull(channel.readOutbound());
            assertTrue(channel.isOpen());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private ServerDuplexChannelHandler handler(ServerProperties properties) {
        GlobalContext context = GlobalContext.builder().properties(properties).build();
        return new ServerDuplexChannelHandler(context);
    }

    private static final class FlushTestChannel extends EmbeddedChannel {

        private ChannelConfig flushConfig;

        private FlushTestChannel(ServerDuplexChannelHandler handler) {
            super(handler);
        }

        @Override
        public ChannelConfig config() {
            if (flushConfig == null) {
                flushConfig = new DefaultChannelConfig(this) {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T> T getOption(ChannelOption<T> option) {
                        if (option == ChannelOption.SO_SNDBUF) {
                            return (T) Integer.valueOf(65536);
                        }
                        return super.getOption(option);
                    }
                };
            }
            return flushConfig;
        }
    }
}
