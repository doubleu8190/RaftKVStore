package cn.ttplatform.wh.data.support;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.support.HeapByteBufferPool;
import cn.ttplatform.wh.support.Pool;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AsyncFileOperatorFlushTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldReadBackEvictedDirtyBlockBeforeBackgroundFlush() throws Exception {
        ServerProperties properties = new ServerProperties();
        properties.setBlockCacheSize(2);
        properties.setBlockFlushInterval(60_000L);
        int blockSize = properties.getBlockSize();
        byte[] data = pattern(blockSize * 3);
        File file = temporaryFolder.newFile("evicted.txt");
        Pool<ByteBuffer> pool = new HeapByteBufferPool(4, blockSize, blockSize * 16);
        AsyncFileOperator operator = new AsyncFileOperator(properties, pool, file);
        try {
            operator.appendBytes(0, data);
            byte[] read = new byte[data.length];
            operator.get(0, read);
            assertArrayEquals(data, read);
        } finally {
            operator.close();
        }
        assertArrayEquals(data, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void shouldDrainAllQueuedDirtyBlocksInBackgroundFlush() throws Exception {
        ServerProperties properties = new ServerProperties();
        properties.setBlockFlushInterval(10L);
        int blockSize = properties.getBlockSize();
        byte[] data = pattern(blockSize * 4);
        File file = temporaryFolder.newFile("batched.txt");
        Pool<ByteBuffer> pool = new HeapByteBufferPool(8, blockSize, blockSize * 16);
        AsyncFileOperator operator = new AsyncFileOperator(properties, pool, file);
        try {
            operator.appendBytes(0, data);
            long deadline = System.nanoTime() + 5_000_000_000L;
            byte[] onDisk = new byte[0];
            while (System.nanoTime() < deadline && onDisk.length < data.length) {
                onDisk = Files.readAllBytes(file.toPath());
                if (onDisk.length < data.length) {
                    Thread.sleep(5L);
                }
            }
            assertTrue("background flusher did not persist all dirty blocks", onDisk.length >= data.length);
            assertArrayEquals(data, Arrays.copyOf(onDisk, data.length));
        } finally {
            operator.close();
        }
    }

    private static byte[] pattern(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }
}
