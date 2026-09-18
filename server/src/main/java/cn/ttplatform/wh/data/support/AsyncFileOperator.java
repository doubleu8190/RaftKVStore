package cn.ttplatform.wh.data.support;

import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.support.LRU;
import cn.ttplatform.wh.support.Pool;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

import static java.nio.file.StandardOpenOption.*;

/**
 * @author Wang Hao
 * @date 2021/6/28 17:26
 */
@Slf4j
public class AsyncFileOperator {

    private final File file;
    private final int blockSize;
    private final FlushStrategy flushStrategy;
    private final FileChannel fileChannel;
    private final Pool<ByteBuffer> byteBufferPool;
    private final LRU<Long, Block> blocks;

    public AsyncFileOperator(ServerProperties properties, Pool<ByteBuffer> byteBufferPool, File file) {
        this.file = file;
        this.byteBufferPool = byteBufferPool;
        try {
            this.fileChannel = FileChannel.open(file.toPath(), READ, WRITE, CREATE);
            this.blockSize = properties.getBlockSize();
            this.blocks = new LRU<>(properties.getBlockCacheSize());
            this.flushStrategy = new PriorityFlushStrategy(file.getName(), properties.getBlockFlushInterval());
            log.info("open the file[{}].", file);
        } catch (IOException e) {
            throw new OperateFileException("failed to open the file channel.", e);
        }
    }

    /**
     * start offset of a block is block id.
     *
     * @param position position exist in [start, end].
     * @return block id
     */
    private long calculateBlockId(long position) {
        return position / blockSize * blockSize;
    }

    private boolean inPool(long blockId) {
        return blocks.get(blockId) != null;
    }

    private void addBlock(long blockId, Block block) {
        // put a block into buffer pool
        LRU.KVEntry<Long, Block> kvEntry = blocks.put(blockId, block);
        if (kvEntry != null) {
            // if pool is full, a latest recent used block will be removed.
            Block removed = kvEntry.getValue();
            removed.cancelExistBit();
            if (removed.dirty()) {
                // Flush synchronously so a dirty block is never evicted and recycled
                // before its contents reach disk. Otherwise, a later read that reloads
                // this block from disk would observe stale data. Normal writes remain
                // asynchronous via the flush strategy below.
                removed.flush();
            }
        }
        flushStrategy.flush(block);
    }

    private Block getBlock(long position, boolean load) {
        long blockId = calculateBlockId(position);
        Block block = blocks.get(blockId);
        if (block == null) {
            // fetch a block from buffer pool, if the block not exist in pool, we will load it from disk, then put it into buffer pool.
            block = new Block(blockId, load);
            addBlock(blockId, block);
        }
        return block;
    }

    public ByteBuffer[] readBytes(long from, long to) {
        int total = (int) (to - from);
        if (total <= 0) {
            return new ByteBuffer[0];
        }
        int bufferSize = (total & (blockSize - 1)) == 0 ? total / blockSize : total / blockSize + 1;
        ByteBuffer[] byteBuffers = new ByteBuffer[bufferSize];
        int index = 0;
        ByteBuffer byteBuffer = byteBufferPool.allocate();
        while (from < to) {
            if (!byteBuffer.hasRemaining()) {
                byteBuffers[index++] = byteBuffer;
                byteBuffer = byteBufferPool.allocate();
            }
            while (from < to && byteBuffer.hasRemaining()) {
                Block block = getBlock(from, true);
                from += block.get((int) (from - block.startOffset), byteBuffer, (int) (to - from));
            }
        }
        if (index == byteBuffers.length - 1) {
            byteBuffer.limit(total - blockSize * index);
        }
        byteBuffers[index] = byteBuffer;
        return byteBuffers;
    }

    public void appendBlock(long position, ByteBuffer byteBuffer) {
        if (byteBuffer.capacity() != blockSize) {
            throw new IllegalArgumentException(String.format("byteBuffer's capacity must be %d, but is %d.", blockSize, byteBuffer.capacity()));
        }
        addBlock(position, new Block(position, byteBuffer));
        byteBuffer.limit(byteBuffer.capacity());
    }

    public void appendBytes(long position, ByteBuffer byteBuffer) {
        int offset = 0;
        byteBuffer.position(0);
        while (byteBuffer.hasRemaining()) {
            Block block = getBlock(position, false);
            block.put((int) (position - block.startOffset), byteBuffer);
            flushStrategy.flush(block);
            position = position + byteBuffer.position() - offset;
            offset = byteBuffer.position();
        }
    }

    public void appendBytes(long position, byte[] bytes) {
        int offset = 0;
        while (offset < bytes.length) {
            Block block = getBlock(position, false);
            int relativePosition = (int) (position - block.startOffset);
            int length = Math.min(bytes.length - offset, blockSize - relativePosition);
            block.put(relativePosition, bytes, offset, length);
            flushStrategy.flush(block);
            offset += length;
            position += length;
        }
    }

    public void write(long position, byte b) {
        Block block = getBlock(position, (position & (blockSize - 1)) != 0);
        block.put((int) (position - block.startOffset), b);
        flushStrategy.flush(block);
    }

    public void appendInt(long position, int v) {
        Block block = getBlock(position, (position & (blockSize - 1)) != 0);
        block.putInt((int) (position - block.startOffset), v);
        flushStrategy.flush(block);
    }


    public void appendLong(long position, long v) {
        Block block = getBlock(position, (position & (blockSize - 1)) != 0);
        if (block.endOffset - position >= Long.BYTES) {
            block.putLong((int) (position - block.startOffset), v);
        } else {
            int value = 0;
            value |= (int) (v >>> Integer.BYTES);
            block.putInt((int) (position - block.startOffset), value);
            flushStrategy.flush(block);
            position += Integer.BYTES;
            block = getBlock(position, (position & (blockSize - 1)) != 0);
            value = 0;
            value |= (int) v;
            block.putInt((int) (position - block.startOffset), value);
        }
        flushStrategy.flush(block);
    }

    public byte read(long position) {
        Block block = getBlock(position, true);
        return block.get((int) (position - block.startOffset));
    }

    public int getInt(long position) {
        Block block = getBlock(position, true);
        return block.getInt((int) (position - block.startOffset));
    }

    public long getLong(long position) {
        Block block = getBlock(position, true);
        if (block.endOffset - position >= Long.BYTES) {
            return block.getLong((int) (position - block.startOffset));
        }
        long l = block.getInt((int) (position - block.startOffset));
        position += Integer.BYTES;
        block = getBlock(position, true);
        long r = block.getInt((int) (position - block.startOffset));
        return (l << Integer.BYTES) | r;
    }

    public void get(long position, byte[] bytes) {
        int offset = 0;
        while (offset < bytes.length) {
            Block block = getBlock(position, true);
            int relativePosition = (int) (position - block.startOffset);
            int length = Math.min(bytes.length - offset, blockSize - relativePosition);
            block.get(relativePosition, bytes, offset, length);
            offset += length;
            position += length;
        }
    }

    public void truncate(long position, long fileSize) {
        long blockId = calculateBlockId(position + blockSize);
        // remove all block that startOffset > offset in buffer pool.
        while (blockId < fileSize) {
            if (inPool(blockId)) {
                LRU.KVEntry<Long, Block> remove = blocks.remove(blockId);
                Block block = remove.getValue();
                block.cancelValidBit();
                block.cancelExistBit();
            }
            blockId += blockSize;
        }
        // remove all matched content in disk.
        try {
            // maybe truncate operation is unnecessary
            fileChannel.truncate(position);
        } catch (IOException e) {
            throw new OperateFileException(String.format("failed to truncate a file at offset[%d].", position), e);
        }
    }

    public void close() {
        flushStrategy.synFlushAll();
        try {
            if (fileChannel.isOpen()) {
                fileChannel.force(true);
                fileChannel.close();
            }
        } catch (IOException e) {
            throw new OperateFileException("failed to close the file channel.", e);
        }
    }

    @ToString
    @EqualsAndHashCode
    public class Block {

        @Getter
        long startOffset;
        long endOffset;
        /**
         * use a byte record state.
         * --------------------valid
         * ------------------------exist
         * ---------------------------dirty
         * 0   0   0   0   0   0   0   0
         */
        volatile byte state;
        ByteBuffer byteBuffer;
        private boolean recycled;

        public Block(long offset, boolean load) {
            this.startOffset = offset / blockSize * blockSize;
            this.endOffset = startOffset + blockSize - 1;
            this.byteBuffer = byteBufferPool.allocate();
            if (load) {
                load();
                this.state = 0x06;
            } else {
                this.state = 0x07;
            }
            log.debug("create a block[{},{}] for {}.", startOffset, endOffset, file);
        }

        public Block(long startOffset, ByteBuffer buffer) {
            this.startOffset = startOffset;
            this.endOffset = startOffset + buffer.capacity() - 1;
            buffer.limit(buffer.capacity());
            this.byteBuffer = buffer;
            this.state = 0x07;
            log.debug("create a block[{},{}] for {}.", startOffset, endOffset, file);
        }

        public void load() {
            try {
                // load the virtual data from disk.
                fileChannel.read(byteBuffer, startOffset);
            } catch (IOException e) {
                throw new OperateFileException(String.format("failed to read %d bytes from file at offset[%d].", byteBuffer.limit(), startOffset), e);
            }
        }

        public void flush() {
            synchronized (this) {
                try {
                    if (valid() && dirty()) {
                        byteBuffer.position(0);
                        byteBuffer.limit(byteBuffer.capacity());
                        fileChannel.write(byteBuffer, startOffset);
                        state = (byte) (state >>> 1 << 1);
                        fileChannel.force(true);
                        log.info("flush a dirty block[{}] into {}.", this, file);
                    }
                } catch (IOException e) {
                    throw new OperateFileException(String.format("failed to write %d bytes into file at offset[%d].", byteBuffer.limit(), startOffset), e);
                } finally {
                    if (!exist() && !recycled) {
                        // the block had been removed from block pool, so we need recycle this buffer only once.
                        recycled = true;
                        recycle();
                    }
                }
            }
        }

        public synchronized void put(int position, ByteBuffer source) {
            byteBuffer.position(position);
            int limit = source.limit();
            if (source.remaining() > byteBuffer.remaining()) {
                source.limit(source.position() + byteBuffer.remaining());
            }
            byteBuffer.put(source);
            source.limit(limit);
            state |= 0x07;
        }

        public synchronized void put(int position, byte[] src, int offset, int length) {
            byteBuffer.position(position);
            byteBuffer.put(src, offset, length);
            state |= 0x07;
        }

        public synchronized void putInt(int position, int i) {
            byteBuffer.position(position);
            byteBuffer.putInt(i);
            state |= 0x07;
        }

        public synchronized void putLong(int position, long l) {
            byteBuffer.position(position);
            byteBuffer.putLong(l);
            state |= 0x07;
        }

        public synchronized void put(int position, byte b) {
            byteBuffer.position(position);
            byteBuffer.put(b);
            state |= 0x07;
        }

        public synchronized int get(int position, ByteBuffer destination, int length) {
            byteBuffer.position(position);
            if (destination.remaining() < byteBuffer.remaining()) {
                length = Math.min(destination.remaining(), length);
            } else {
                length = Math.min(byteBuffer.remaining(), length);
            }
            byteBuffer.limit(byteBuffer.position() + length);
            destination.put(byteBuffer);
            byteBuffer.limit(byteBuffer.capacity());
            return length;
        }

        public synchronized void get(int position, byte[] dst, int offset, int length) {
            byteBuffer.position(position);
            byteBuffer.get(dst, offset, length);
        }

        public synchronized byte get(int position) {
            byteBuffer.position(position);
            return byteBuffer.get();
        }

        public synchronized int getInt(int position) {
            byteBuffer.position(position);
            return byteBuffer.getInt();
        }

        public synchronized long getLong(int position) {
            byteBuffer.position(position);
            return byteBuffer.getLong();
        }

        public synchronized ByteBuffer getByteBuffer() {
            return byteBuffer;
        }

        public boolean valid() {
            return (state & 0x04) == 0x04;
        }

        public boolean dirty() {
            return (state & 0x01) == 0x01;
        }

        public boolean exist() {
            return (state & 0x02) == 0x02;
        }

        public synchronized void cancelValidBit() {
            state &= ~0x04;
        }

        public synchronized void cancelExistBit() {
            state &= ~0x02;
        }

        public void recycle() {
            byteBufferPool.recycle(byteBuffer);
        }
    }
}
