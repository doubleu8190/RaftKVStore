package cn.ttplatform.wh.support;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.cmd.GetClusterInfoCommand;
import cn.ttplatform.wh.cmd.RequestFailedCommand;
import cn.ttplatform.wh.cmd.factory.GetClusterInfoCommandSerializer;
import cn.ttplatform.wh.cmd.factory.RequestFailedCommandSerializer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.util.Arrays;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class DistributableCodecTest {

    private EmbeddedChannel channel;

    @Before
    public void setUp() {
        Pool<io.protostuff.LinkedBuffer> pool = new FixedSizeLinkedBufferPool(4);
        DistributableSerializerRegistry registry = new DistributableSerializerRegistry();
        registry.register(new GetClusterInfoCommandSerializer(pool));
        registry.register(new RequestFailedCommandSerializer(pool));
        channel = new EmbeddedChannel(new DistributableCodec(registry));
    }

    @After
    public void tearDown() {
        if (channel != null) {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldRoundTripValidFrame() {
        byte[] frame = validFrame();

        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(frame)));

        Object decoded = channel.readInbound();
        assertTrue(decoded instanceof GetClusterInfoCommand);
        assertNull(channel.readInbound());
        assertTrue(channel.isOpen());
    }

    @Test
    public void shouldReportUnknownTypeAndKeepFollowingFrameAligned() {
        ByteBuf invalid = Unpooled.buffer();
        invalid.writeInt(999);
        invalid.writeInt(3);
        invalid.writeBytes(new byte[] {1, 2, 3});

        channel.writeInbound(invalid);
        channel.runPendingTasks();

        ByteBuf failed = channel.readOutbound();
        assertNotNull(failed);
        assertTrue(channel.writeInbound(failed));
        Object response = channel.readInbound();
        assertTrue(response instanceof RequestFailedCommand);
        assertEquals("unknown message type[999]", ((RequestFailedCommand) response).getFailedMessage());
        assertTrue(channel.isOpen());

        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(validFrame())));
        assertTrue(channel.readInbound() instanceof GetClusterInfoCommand);
        assertNull(channel.readInbound());
    }

    @Test
    public void shouldWaitForTruncatedFrameAndDecodeAfterRemainingBytesArrive() {
        byte[] frame = validFrame();
        int[] boundaries = {3, 7, Math.min(frame.length - 1, 9), frame.length};
        int previous = 0;
        for (int boundary : boundaries) {
            ByteBuf chunk = Unpooled.wrappedBuffer(Arrays.copyOfRange(frame, previous, boundary));
            boolean produced = channel.writeInbound(chunk);
            if (boundary < frame.length) {
                assertFalse(produced);
                assertNull(channel.readInbound());
            } else {
                assertTrue(produced);
            }
            previous = boundary;
        }

        assertTrue(channel.readInbound() instanceof GetClusterInfoCommand);
        assertNull(channel.readInbound());
        assertTrue(channel.isOpen());
    }

    @Test
    public void shouldRejectNegativeContentLengthAndCloseChannel() {
        ByteBuf frame = Unpooled.buffer(12);
        frame.writeInt(8);
        frame.writeInt(-1);
        frame.writeInt(0);

        assertFalse(channel.writeInbound(frame));

        assertFalse(channel.isOpen());
        assertNull(channel.readInbound());
        assertNull(channel.readOutbound());
    }

    @Test
    public void shouldRejectContentLengthBeyondLimitAndCloseChannel() {
        ByteBuf frame = Unpooled.buffer(12);
        frame.writeInt(8);
        frame.writeInt(DistributableCodec.MAX_FRAME_CONTENT_LENGTH + 1);
        frame.writeInt(0);

        assertFalse(channel.writeInbound(frame));

        assertFalse(channel.isOpen());
        assertNull(channel.readInbound());
        assertNull(channel.readOutbound());
    }

    @Test
    public void shouldRejectMaximumContentLengthOverflowAndCloseChannel() {
        ByteBuf frame = Unpooled.buffer(12);
        frame.writeInt(8);
        frame.writeInt(Integer.MAX_VALUE);
        frame.writeInt(0);

        assertFalse(channel.writeInbound(frame));

        assertFalse(channel.isOpen());
        assertNull(channel.readInbound());
        assertNull(channel.readOutbound());
    }

    @Test
    public void shouldWaitForFrameAtContentLengthLimitInsteadOfClosing() {
        ByteBuf frame = Unpooled.buffer(8);
        frame.writeInt(8);
        frame.writeInt(DistributableCodec.MAX_FRAME_CONTENT_LENGTH);

        assertFalse(channel.writeInbound(frame));

        assertTrue(channel.isOpen());
        assertNull(channel.readInbound());
    }

    private byte[] validFrame() {
        EmbeddedChannel encoder = new EmbeddedChannel(new DistributableCodec(registryWithFailedCommandSerializer()));
        try {
            encoder.writeOutbound(GetClusterInfoCommand.builder().id("request-1").build());
            ByteBuf encoded = encoder.readOutbound();
            byte[] bytes = new byte[encoded.readableBytes()];
            encoded.getBytes(encoded.readerIndex(), bytes);
            ReferenceCountUtil.release(encoded);
            return bytes;
        } finally {
            encoder.finishAndReleaseAll();
        }
    }

    private DistributableSerializerRegistry registryWithFailedCommandSerializer() {
        Pool<io.protostuff.LinkedBuffer> pool = new FixedSizeLinkedBufferPool(4);
        DistributableSerializerRegistry registry = new DistributableSerializerRegistry();
        registry.register(new GetClusterInfoCommandSerializer(pool));
        registry.register(new RequestFailedCommandSerializer(pool));
        return registry;
    }
}
