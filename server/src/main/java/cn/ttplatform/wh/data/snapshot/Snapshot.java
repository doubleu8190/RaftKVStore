package cn.ttplatform.wh.data.snapshot;

import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFactory;
import cn.ttplatform.wh.data.support.SyncFileOperator;
import cn.ttplatform.wh.support.Pool;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * @author Wang Hao
 * @date 2021/2/4 23:34
 */
@Setter
@Getter
@Slf4j
public class Snapshot {

    // Configuration metadata precedes the key-value bytes in new cluster snapshots.
    // The leading zero byte distinguishes the header from a legacy Protostuff payload.
    private static final long CONFIGURATION_MAGIC = 0x0052414654434647L;
    private static final int CONFIGURATION_FIELDS = 4 * Integer.BYTES;

    public static byte[] configurationHeader(Log configuration) {
        byte[] command = configuration.getCommand();
        return ByteBuffer.allocate(Long.BYTES + CONFIGURATION_FIELDS + command.length)
                .putLong(CONFIGURATION_MAGIC)
                .putInt(configuration.getType())
                .putInt(configuration.getTerm())
                .putInt(configuration.getIndex())
                .putInt(command.length)
                .put(command)
                .array();
    }

    public static Log readConfiguration(ByteBuffer data, int snapshotIndex) {
        if (data.remaining() < Long.BYTES || data.getLong(data.position()) != CONFIGURATION_MAGIC) {
            return null;
        }
        data.getLong();
        if (data.remaining() < CONFIGURATION_FIELDS) {
            throw new IllegalStateException("incomplete snapshot configuration header");
        }
        int type = data.getInt();
        int term = data.getInt();
        int index = data.getInt();
        int length = data.getInt();
        if ((type != Log.OLD_NEW && type != Log.NEW) || term < 0 || index < 0 || index > snapshotIndex
                || length < 0 || length > data.remaining()) {
            throw new IllegalStateException("invalid snapshot configuration header");
        }
        byte[] command = new byte[length];
        data.get(command);
        return LogFactory.createEntry(type, term, index, command);
    }


    private final SyncFileOperator fileOperator;
    private final Pool<ByteBuffer> byteBufferPool;
    private final SnapshotFileMetadataRegion snapshotFileMetadataRegion;

    public Snapshot(File file, SnapshotFileMetadataRegion snapshotFileMetadataRegion, Pool<ByteBuffer> byteBufferPool) {
        this.snapshotFileMetadataRegion = snapshotFileMetadataRegion;
        this.fileOperator = new SyncFileOperator(file, byteBufferPool);
        this.byteBufferPool = byteBufferPool;
    }

    public int getLastIncludeIndex() {
        return snapshotFileMetadataRegion.getLastIncludeIndex();
    }

    public int getLastIncludeTerm() {
        return snapshotFileMetadataRegion.getLastIncludeTerm();
    }

    public byte[] read(long offset, int length) {
        if (isEmpty()) {
            log.debug("snapshot file is empty.");
            return new byte[0];
        }
        long fileSize = snapshotFileMetadataRegion.getFileSize();
        if (offset > fileSize) {
            throw new IllegalStateException(String.format("offset[%d] out of bound[%d].", offset, fileSize));
        }
        length = Math.min(length, (int) (fileSize - offset));
        return fileOperator.readBytes(offset, length);
    }

    public ByteBuffer read() {
        int fileSize = (int) snapshotFileMetadataRegion.getFileSize();
        ByteBuffer byteBuffer = byteBufferPool.allocate(fileSize);
        fileOperator.readBytes(0, byteBuffer, fileSize);
        return byteBuffer;
    }

    public boolean isEmpty() {
        return snapshotFileMetadataRegion.getFileSize() == 0;
    }

    public long size() {
        return snapshotFileMetadataRegion.getFileSize();
    }

    public void close() {
        fileOperator.close();
    }

}
