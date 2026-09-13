package cn.ttplatform.wh.data.log;

import cn.ttplatform.wh.data.support.MetadataRegion;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;

import static cn.ttplatform.wh.data.FileConstant.LOG_FILE_HEADER_SPACE_POSITION;
import static cn.ttplatform.wh.data.FileConstant.LOG_FILE_HEADER_SPACE_SIZE;

/**
 * @author Wang Hao
 * @date 2021/7/1 14:12
 */
@Slf4j
public class LogFileMetadataRegion {

    private static final int RELATIVE_LOG_FILE_SIZE_FIELD_POSITION = 0;
    private static final int RELATIVE_LAST_INDEX_FIELD_POSITION = 8;
    private static final int RELATIVE_COMMIT_INDEX_FIELD_POSITION = 12;
    private final MetadataRegion region;
    @Getter
    private long fileSize;
    @Getter
    private int lastIndex;
    @Getter
    private int commitIndex;

    public LogFileMetadataRegion(File file) {
        this(file, LOG_FILE_HEADER_SPACE_POSITION, LOG_FILE_HEADER_SPACE_SIZE);
    }

    public LogFileMetadataRegion(File file, long position, long regionSize) {
        this.region = new MetadataRegion(file, position, regionSize);
        this.fileSize = region.readLong(RELATIVE_LOG_FILE_SIZE_FIELD_POSITION);
        this.lastIndex = region.readInt(RELATIVE_LAST_INDEX_FIELD_POSITION);
        this.commitIndex = region.readInt(RELATIVE_COMMIT_INDEX_FIELD_POSITION);
    }


    public void clear() {
        recordFileSize(0L);
        recordLastIndex(0);
        recordCommitIndex(0);
    }

    public void recordFileSize(long size) {
        if (size != fileSize) {
            region.writeLong(RELATIVE_LOG_FILE_SIZE_FIELD_POSITION, size);
            fileSize = size;
        }
    }

    public void recordLastIndex(int index) {
        if (index != lastIndex) {
            region.writeInt(RELATIVE_LAST_INDEX_FIELD_POSITION, index);
            lastIndex = index;
        }
    }

    public void recordCommitIndex(int index) {
        if (index != commitIndex) {
            region.writeInt(RELATIVE_COMMIT_INDEX_FIELD_POSITION, index);
            commitIndex = index;
        }
    }

    public void copyFrom(LogFileMetadataRegion source) {
        recordFileSize(source.getFileSize());
        recordLastIndex(source.getLastIndex());
        recordCommitIndex(source.getCommitIndex());
        force();
    }

    public void force() {
        region.force();
    }
}
