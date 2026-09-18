package cn.ttplatform.wh.data.support;

import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.support.Pool;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

import static java.nio.file.StandardOpenOption.*;

/**
 * @author Wang Hao
 * @date 2021/6/28 12:45
 */
@Slf4j
public class SyncFileOperator {

    private final FileChannel fileChannel;
    private final Pool<ByteBuffer> bufferPool;

    public SyncFileOperator(File file, Pool<ByteBuffer> bufferPool) {
        try {
            this.bufferPool = bufferPool;
            // DSYNC ensures every write is synchronously persisted to the underlying storage device.
            this.fileChannel = FileChannel.open(file.toPath(), READ, WRITE, CREATE, DSYNC);
        } catch (IOException e) {
            throw new OperateFileException("failed to open file channel.", e);
        }
    }

    public void append(long position, byte[] bytes, int length) {
        if (length < 0 || length > bytes.length) {
            throw new IllegalArgumentException("invalid byte array length: " + length);
        }
        ByteBuffer byteBuffer = bufferPool.allocate(length);
        byteBuffer.put(bytes, 0, length);
        byteBuffer.flip();
        try {
            writeFully(byteBuffer, position);
        } catch (IOException e) {
            throw new OperateFileException(String.format("failed to write %d bytes into file at position[%d].", length, position), e);
        } finally {
            bufferPool.recycle(byteBuffer);
        }
    }

    public int append(long position, ByteBuffer byteBuffer, int length) {
        if (length < 0 || length > byteBuffer.capacity()) {
            throw new IllegalArgumentException("invalid byte buffer length: " + length);
        }
        byteBuffer.limit(length);
        byteBuffer.position(0);
        try {
            return writeFully(byteBuffer, position);
        } catch (IOException e) {
            throw new OperateFileException(String.format("failed to write %d bytes into file at position[%d].", length, position), e);
        }
    }

    public byte[] readBytes(long position, int length) {
        ByteBuffer byteBuffer = bufferPool.allocate(length);
        try {
            readBytes(position, byteBuffer, length);
            byte[] res = new byte[length];
            byteBuffer.get(res, 0, length);
            return res;
        } finally {
            bufferPool.recycle(byteBuffer);
        }
    }

    public void readBytes(long position, ByteBuffer byteBuffer, int length) {
        if (length < 0 || length > byteBuffer.capacity()) {
            throw new IllegalArgumentException("invalid read length: " + length);
        }
        byteBuffer.clear();
        byteBuffer.limit(length);
        try {
            int read = 0;
            while (read < length) {
                int current = fileChannel.read(byteBuffer, position + read);
                if (current < 0) {
                    throw new OperateFileException(String.format(
                            "unexpected end of file after reading %d of %d bytes at position[%d].",
                            read, length, position));
                }
                if (current == 0) {
                    Thread.onSpinWait();
                    continue;
                }
                read += current;
            }
        } catch (IOException e) {
            throw new OperateFileException(String.format("failed to read %d bytes from file at position[%d].", length, position), e);
        }
        byteBuffer.flip();
    }

    private int writeFully(ByteBuffer byteBuffer, long position) throws IOException {
        int written = 0;
        while (byteBuffer.hasRemaining()) {
            int current = fileChannel.write(byteBuffer, position + written);
            if (current == 0) {
                Thread.onSpinWait();
                continue;
            }
            written += current;
        }
        return written;
    }

    public void truncate(long position) {
        try {
            position = Math.max(0, position);
            fileChannel.truncate(position);
        } catch (IOException e) {
            throw new OperateFileException(String.format("failed to truncate a file at position[%d].", position), e);
        }
    }

    public void close() {
        try {
            if (fileChannel.isOpen()) {
                fileChannel.force(true);
                fileChannel.close();
            }
        } catch (IOException e) {
            throw new OperateFileException("failed to close a file channel.", e);
        }
    }

}
