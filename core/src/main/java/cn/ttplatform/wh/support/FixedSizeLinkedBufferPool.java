package cn.ttplatform.wh.support;

import io.protostuff.LinkedBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Bounded, non-blocking pool of reusable serialization buffers.
 */
public class FixedSizeLinkedBufferPool implements Pool<LinkedBuffer> {

    private final BlockingQueue<LinkedBuffer> bufferQueue;

    public FixedSizeLinkedBufferPool(int size) {
        bufferQueue = new ArrayBlockingQueue<>(size);
    }

    @Override
    public LinkedBuffer allocate() {
        LinkedBuffer buffer = bufferQueue.poll();
        return buffer == null ? LinkedBuffer.allocate() : buffer;
    }

    @Override
    public void recycle(LinkedBuffer buffer) {
        if (buffer == null) {
            return;
        }
        buffer.clear();
        bufferQueue.offer(buffer);
    }

}
