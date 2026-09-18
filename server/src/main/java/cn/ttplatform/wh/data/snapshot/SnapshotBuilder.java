package cn.ttplatform.wh.data.snapshot;

import cn.ttplatform.wh.data.FileConstant;
import cn.ttplatform.wh.data.support.SyncFileOperator;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.support.Pool;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;

/**
 * @author Wang Hao
 * @date 2021/5/17 16:30
 */
@Slf4j
public class SnapshotBuilder {

    @Getter
    private File file;
    @Getter
    private String snapshotSource;
    private SyncFileOperator fileOperator;
    @Getter
    private int lastIncludeIndex;
    @Getter
    private int lastIncludeTerm;
    private final File parent;
    private final Pool<ByteBuffer> byteBufferPool;
    private final SnapshotFileMetadataRegion snapshotFileMetadataRegion;
    private final SnapshotFileMetadataRegion generatingSnapshotFileMetadataRegion;
    private boolean completed;

    public SnapshotBuilder(File parent, Pool<ByteBuffer> byteBufferPool, SnapshotFileMetadataRegion snapshotFileMetadataRegion,
                           SnapshotFileMetadataRegion generatingSnapshotFileMetadataRegion) {
        this.snapshotFileMetadataRegion = snapshotFileMetadataRegion;
        this.generatingSnapshotFileMetadataRegion = generatingSnapshotFileMetadataRegion;
        this.byteBufferPool = byteBufferPool;
        this.parent = parent;
    }

    public void setBaseInfo(int lastIncludeIndex, int lastIncludeTerm, String snapshotSource) {
        if (fileOperator != null) {
            fileOperator.close();
        }
        this.lastIncludeIndex = lastIncludeIndex;
        this.lastIncludeTerm = lastIncludeTerm;
        this.snapshotSource = snapshotSource;
        this.file = FileConstant.newSnapshotFile(parent, lastIncludeIndex, lastIncludeTerm);
        try {
            Files.deleteIfExists(file.toPath());
            Files.createFile(file.toPath());
        } catch (IOException e) {
            throw new OperateFileException("failed to delete or create file.", e);
        }
        generatingSnapshotFileMetadataRegion.clear();
        generatingSnapshotFileMetadataRegion.recordLastIncludeIndex(lastIncludeIndex);
        generatingSnapshotFileMetadataRegion.recordLastIncludeTerm(lastIncludeTerm);
        this.fileOperator = new SyncFileOperator(file, byteBufferPool);
        this.completed = false;
    }

    public long getInstallOffset() {
        return generatingSnapshotFileMetadataRegion.getFileSize();
    }

    public void append(byte[] chunk) {
        if (chunk.length == 0) {
            log.debug("chunk size is 0.");
            return;
        }
        long fileSize = generatingSnapshotFileMetadataRegion.getFileSize();
        fileOperator.append(fileSize, chunk, chunk.length);
        generatingSnapshotFileMetadataRegion.recordFileSize(fileSize + chunk.length);
    }

    public void complete() {
        if (completed) {
            return;
        }
        fileOperator.close();
        fileOperator = null;
        generatingSnapshotFileMetadataRegion.force();
        completed = true;
    }

    /** Commit the already durable snapshot data to the formal metadata slot. */
    public void commit() {
        if (!completed) {
            throw new IllegalStateException("snapshot data must be completed before metadata is committed");
        }
        snapshotFileMetadataRegion.recordLastIncludeIndex(lastIncludeIndex);
        snapshotFileMetadataRegion.recordLastIncludeTerm(lastIncludeTerm);
        // Write the size last. The surrounding transaction records use it as
        // the final visibility field for this snapshot descriptor.
        snapshotFileMetadataRegion.recordFileSize(generatingSnapshotFileMetadataRegion.getFileSize());
        // The data file has already been forced by complete().  This region is
        // the commit record used during recovery.
        snapshotFileMetadataRegion.force();
    }

}
