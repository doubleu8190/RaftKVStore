package cn.ttplatform.wh.data;

import static cn.ttplatform.wh.data.FileConstant.METADATA_FILE_NAME;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.index.AsyncLogIndexFile;
import cn.ttplatform.wh.data.index.LogIndex;
import cn.ttplatform.wh.data.index.LogIndexFileMetadataRegion;
import cn.ttplatform.wh.data.index.LogIndexOperation;
import cn.ttplatform.wh.data.index.SyncLogIndexFile;
import cn.ttplatform.wh.data.log.AsyncLogFile;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFileMetadataRegion;
import cn.ttplatform.wh.data.log.LogOperation;
import cn.ttplatform.wh.data.log.SyncLogFile;
import cn.ttplatform.wh.data.snapshot.Snapshot;
import cn.ttplatform.wh.data.snapshot.SnapshotBuilder;
import cn.ttplatform.wh.data.snapshot.SnapshotFileMetadataRegion;
import cn.ttplatform.wh.data.support.Bits;
import cn.ttplatform.wh.exception.IncorrectLogIndexNumberException;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.group.Endpoint;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.InstallSnapshotMessage;
import cn.ttplatform.wh.support.FixedSizeDirectByteBufferPool;
import cn.ttplatform.wh.support.Message;
import cn.ttplatform.wh.support.Pool;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * @author Wang Hao
 * @date 2021/2/4 16:55
 */
public class DataManager {

    /**
     * Maximum number of bytes that can be read at a time. Must be a multiple of 20.
     */
    public static final int MAX_CHUNK_SIZE = 20 * 1024 * 1024;
    private static final int MIN_RECENT_LOG_CACHE_SIZE = 2048;
    private static final int MAX_RECENT_LOG_CACHE_SIZE = 65536;
    private final Logger logger = LoggerFactory.getLogger(DataManager.class);
    private final Pool<ByteBuffer> byteBufferPool;
    private final Pool<ByteBuffer> fixedByteBufferPool;
    private final GlobalContext context;
    private final File base;

    private LogOperation logOperation;
    private final LogFileMetadataRegion logFileMetadataRegion;
    private final LogFileMetadataRegion generatingLogFileMetadataRegion;
    private final Map<Integer, RecentLog> recentLogs;
    private boolean logMetadataDirty;

    private Snapshot snapshot;
    @Getter
    private final SnapshotFileMetadataRegion snapshotFileMetadataRegion;
    private final SnapshotFileMetadataRegion previousSnapshotFileMetadataRegion;

    private final SnapshotBuilder snapshotBuilder;
    @Getter
    private final SnapshotFileMetadataRegion generatingSnapshotFileMetadataRegion;
    @Getter
    private volatile boolean snapshotInstallationInProgress;
    private volatile boolean snapshotInstallationCompleting;

    private LogIndexOperation logIndexOperation;
    private final LogIndexFileMetadataRegion logIndexFileMetadataRegion;
    private final LogIndexFileMetadataRegion generatingLogIndexFileMetadataRegion;
    @Getter
    private int commitIndex;
    @Getter
    private int nextIndex;

    public DataManager(GlobalContext context) {
        this.context = context;
        ServerProperties properties = context.getProperties();

        this.byteBufferPool = context.getByteBufferPool();
        this.fixedByteBufferPool = new FixedSizeDirectByteBufferPool(properties.getBlockCacheSize(), properties.getBlockSize());
        int recentCapacity = Math.min(MAX_RECENT_LOG_CACHE_SIZE,
                Math.max(MIN_RECENT_LOG_CACHE_SIZE, properties.getMaxTransferLogs() + 128));
        this.recentLogs = new LinkedHashMap<>((int) (recentCapacity / 0.75f) + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, RecentLog> eldest) {
                return size() > recentCapacity;
            }
        };

        this.base = properties.getBase();
        File metaFile = new File(base, METADATA_FILE_NAME);
        this.logFileMetadataRegion = FileConstant.getLogFileMetadataRegion(metaFile);
        this.generatingLogFileMetadataRegion = FileConstant.getGeneratingLogFileMetadataRegion(metaFile);
        this.snapshotFileMetadataRegion = FileConstant.getSnapshotFileMetadataRegion(metaFile);
        this.generatingSnapshotFileMetadataRegion = FileConstant.getGeneratingSnapshotFileMetadataRegion(metaFile);
        this.previousSnapshotFileMetadataRegion = FileConstant.getPreviousSnapshotFileMetadataRegion(metaFile);
        this.logIndexFileMetadataRegion = FileConstant.getLogIndexFileMetadataRegion(metaFile);
        this.generatingLogIndexFileMetadataRegion = FileConstant.getGeneratingLogIndexFileMetadataRegion(metaFile);

        recoverSnapshotMetadataCommit();
        recoverCommittedSnapshotMetadata();

        File latestSnapshotFile = FileConstant.getSnapshotFile(base,
                snapshotFileMetadataRegion.getLastIncludeIndex(), snapshotFileMetadataRegion.getLastIncludeTerm());
        normalizeSnapshotMetadata(latestSnapshotFile);
        this.snapshot = new Snapshot(latestSnapshotFile, snapshotFileMetadataRegion, byteBufferPool);

        String path = latestSnapshotFile.getPath();
        File latestLogFile = FileConstant.getMatchedLogFile(path);
        File latestLogIndexFile = FileConstant.getMatchedLogIndexFile(path);
        normalizeLogMetadata(latestLogFile, latestLogIndexFile);
        normalizeLogIndexMetadata(latestLogIndexFile);
        if (properties.isSynLogFlush()) {
            this.logOperation = new SyncLogFile(latestLogFile, byteBufferPool, logFileMetadataRegion);
            this.logIndexOperation = new SyncLogIndexFile(latestLogIndexFile, logIndexFileMetadataRegion, byteBufferPool,
                    snapshot.getLastIncludeIndex());
        } else {
            this.logOperation = new AsyncLogFile(latestLogFile, properties, fixedByteBufferPool, logFileMetadataRegion);
            this.logIndexOperation = new AsyncLogIndexFile(latestLogIndexFile, properties, fixedByteBufferPool,
                    snapshot.getLastIncludeIndex(), logIndexFileMetadataRegion);
        }

        if (!logOperation.isEmpty() && logIndexOperation.isEmpty()) {
            // means that the index file is wrong or missing.
            rebuildIndexFile();
        }
        this.snapshotBuilder = new SnapshotBuilder(base, byteBufferPool, snapshotFileMetadataRegion,
                generatingSnapshotFileMetadataRegion);
        int lastIndex = logIndexOperation.isEmpty()
                ? snapshot.getLastIncludeIndex()
                : logIndexOperation.getMaxIndex();
        if (logFileMetadataRegion.getLastIndex() != lastIndex) {
            logFileMetadataRegion.recordLastIndex(lastIndex);
        }
        this.commitIndex = Math.max(snapshot.getLastIncludeIndex(),
                Math.min(logFileMetadataRegion.getCommitIndex(), lastIndex));
        if (logFileMetadataRegion.getCommitIndex() != this.commitIndex) {
            logFileMetadataRegion.recordCommitIndex(this.commitIndex);
        }
        logFileMetadataRegion.force();
        this.nextIndex = lastIndex + 1;
    }

    /**
     * The formal snapshot header is the transaction commit point. If it
     * matches the generating snapshot header, a crash happened after the new
     * files became committed but before all derived log headers were copied.
     */
    private void recoverCommittedSnapshotMetadata() {
        boolean committedGeneration = snapshotFileMetadataRegion.getLastIncludeIndex()
                == generatingSnapshotFileMetadataRegion.getLastIncludeIndex()
                && snapshotFileMetadataRegion.getLastIncludeTerm()
                == generatingSnapshotFileMetadataRegion.getLastIncludeTerm()
                && snapshotFileMetadataRegion.getFileSize()
                == generatingSnapshotFileMetadataRegion.getFileSize()
                && snapshotFileMetadataRegion.getLastIncludeIndex() > 0;
        if (!committedGeneration) {
            return;
        }
        int lastIncludeIndex = snapshotFileMetadataRegion.getLastIncludeIndex();
        int lastIncludeTerm = snapshotFileMetadataRegion.getLastIncludeTerm();
        recoverCommittedSnapshotFiles(lastIncludeIndex, lastIncludeTerm);
        logger.warn("recover log metadata for committed snapshot[index={}, term={}]",
                lastIncludeIndex, lastIncludeTerm);
        logFileMetadataRegion.copyFrom(generatingLogFileMetadataRegion);
        logIndexFileMetadataRegion.copyFrom(generatingLogIndexFileMetadataRegion);
        clearGeneratingMetadata();
    }

    /**
     * A negative size in the previous-snapshot region marks an in-progress
     * replacement. It preserves the old descriptor until the new formal
     * descriptor is fully durable, so a partially written mmap header never
     * becomes the recovery target.
     */
    private void recoverSnapshotMetadataCommit() {
        long encodedPreviousSize = previousSnapshotFileMetadataRegion.getFileSize();
        if (encodedPreviousSize >= 0) {
            return;
        }
        boolean newDescriptorCommitted = snapshotFileMetadataRegion.getLastIncludeIndex()
                == generatingSnapshotFileMetadataRegion.getLastIncludeIndex()
                && snapshotFileMetadataRegion.getLastIncludeTerm()
                == generatingSnapshotFileMetadataRegion.getLastIncludeTerm()
                && snapshotFileMetadataRegion.getFileSize()
                == generatingSnapshotFileMetadataRegion.getFileSize();
        if (!newDescriptorCommitted) {
            long previousSize = -encodedPreviousSize - 1;
            snapshotFileMetadataRegion.recordLastIncludeIndex(previousSnapshotFileMetadataRegion.getLastIncludeIndex());
            snapshotFileMetadataRegion.recordLastIncludeTerm(previousSnapshotFileMetadataRegion.getLastIncludeTerm());
            snapshotFileMetadataRegion.recordFileSize(previousSize);
            snapshotFileMetadataRegion.force();
        }
        previousSnapshotFileMetadataRegion.clear();
        previousSnapshotFileMetadataRegion.force();
    }

    private void recoverCommittedSnapshotFiles(int lastIncludeIndex, int lastIncludeTerm) {
        try {
            recoverCommittedFile(FileConstant.newSnapshotFile(base, lastIncludeIndex, lastIncludeTerm),
                    FileConstant.getSnapshotFile(base, lastIncludeIndex, lastIncludeTerm),
                    snapshotFileMetadataRegion.getFileSize());
            recoverCommittedFile(FileConstant.newLogFile(base, lastIncludeIndex, lastIncludeTerm),
                    FileConstant.getLogFile(base, lastIncludeIndex, lastIncludeTerm),
                    generatingLogFileMetadataRegion.getFileSize());
            recoverCommittedFile(FileConstant.newLogIndexFile(base, lastIncludeIndex, lastIncludeTerm),
                    FileConstant.getLogIndexFile(base, lastIncludeIndex, lastIncludeTerm),
                    generatingLogIndexFileMetadataRegion.getFileSize());
        } catch (IOException e) {
            throw new OperateFileException("failed to recover committed snapshot files.", e);
        }
    }

    private void recoverCommittedFile(File generatingFile, File formalFile, long expectedSize) throws IOException {
        if (generatingFile.isFile()) {
            promoteFile(generatingFile, formalFile);
        }
        if (expectedSize > 0 && (!formalFile.isFile() || formalFile.length() < expectedSize)) {
            throw new OperateFileException(String.format(
                    "committed file[%s] is missing or truncated, expected size[%d].",
                    formalFile, expectedSize));
        }
    }

    /**
     * A crash can leave the physical log truncated after its metadata was
     * written. Reset the derived fields and rebuild the index from the
     * surviving complete log file rather than reading beyond its end.
     */
    private void normalizeLogMetadata(File logFile, File indexFile) {
        long recordedSize = logFileMetadataRegion.getFileSize();
        long physicalSize = logFile.isFile() ? logFile.length() : 0L;
        if (recordedSize <= physicalSize) {
            return;
        }
        logger.warn("log metadata size[{}] exceeds file[{}] size[{}], rebuild index",
            recordedSize, logFile, physicalSize);
        logFileMetadataRegion.recordFileSize(physicalSize);
        logFileMetadataRegion.recordLastIndex(0);
        logIndexFileMetadataRegion.clear();
        logFileMetadataRegion.force();
        logIndexFileMetadataRegion.force();
    }

    /**
     * The formal snapshot metadata is the commit record for a snapshot.  A
     * newer file can be left behind by a crash while a snapshot is being
     * generated or installed, so directory order must never be used to choose
     * the file during recovery.
     */
    private void normalizeSnapshotMetadata(File snapshotFile) {
        long recordedSize = snapshotFileMetadataRegion.getFileSize();
        int lastIncludeIndex = snapshotFileMetadataRegion.getLastIncludeIndex();
        int lastIncludeTerm = snapshotFileMetadataRegion.getLastIncludeTerm();
        if (recordedSize < 0 || lastIncludeIndex < 0 || lastIncludeTerm < 0
                || (lastIncludeIndex == 0 && (lastIncludeTerm != 0 || recordedSize != 0))) {
            throw new OperateFileException(String.format(
                    "invalid snapshot metadata[size=%d,lastIncludeIndex=%d,lastIncludeTerm=%d].",
                    recordedSize, lastIncludeIndex, lastIncludeTerm));
        }
        if (lastIncludeIndex > 0 && !snapshotFile.isFile()) {
            throw new OperateFileException(String.format(
                    "committed snapshot file[%s] is missing.", snapshotFile));
        }
        long physicalSize = snapshotFile.isFile() ? snapshotFile.length() : 0L;
        if (recordedSize > physicalSize) {
            throw new OperateFileException(String.format(
                    "snapshot metadata size[%d] exceeds file[%s] size[%d].",
                    recordedSize, snapshotFile, physicalSize));
        }
    }

    /**
     * The metadata header is updated before a process can be killed, while a
     * separate index file may still be missing or truncated. Do not let a
     * stale logical size make the index reader seek past the physical file;
     * clearing the index metadata causes the existing log to be scanned and
     * the index to be rebuilt below.
     */
    private void normalizeLogIndexMetadata(File indexFile) {
        long recordedSize = logIndexFileMetadataRegion.getFileSize();
        long physicalSize = indexFile.isFile() ? indexFile.length() : 0L;
        boolean invalidSize = recordedSize < 0
            || recordedSize % LogIndex.BYTES != 0
            || recordedSize > physicalSize;
        if (invalidSize) {
            logger.warn("log index metadata size[{}] is inconsistent with file[{}] size[{}], rebuild index",
                recordedSize, indexFile, physicalSize);
            logIndexFileMetadataRegion.clear();
            logIndexFileMetadataRegion.force();
        }
    }

    /**
     * Rebuild the index file based on the log file
     */
    private void rebuildIndexFile() {
        rebuildIndexFile(logOperation, logIndexOperation);
    }

    private void rebuildIndexFile(LogOperation sourceLogOperation, LogIndexOperation destinationLogIndexOperation) {
        ByteBuffer[] buffers = sourceLogOperation.read();
        ByteBuffer destination = byteBufferPool.allocate(MAX_CHUNK_SIZE);
        try {
            int position = 0;
            int blockSize = buffers[0].capacity();
            int fileSize = (int) sourceLogOperation.size();
            while (position < fileSize) {
                while (position < fileSize && destination.hasRemaining()) {
                    int cur = position / blockSize;
                    ByteBuffer source = buffers[cur];
                    source.position(position % blockSize);
                    int count = 0;
                    while (count < Log.HEADER_BYTES) {
                        if (!source.hasRemaining() && cur < buffers.length - 1) {
                            source = buffers[++cur];
                            source.position(0);
                        }
                        destination.put(source.get());
                        count++;
                    }
                    int offset = destination.position() - Integer.BYTES;
                    destination.position(offset);
                    int contentLength = Bits.getInt(destination);
                    destination.position(offset);
                    Bits.putLong(position, destination);
                    position = position + Log.HEADER_BYTES + contentLength;
                }
                destination.limit(destination.position());
                destinationLogIndexOperation.append(destination);
                destination.clear();
            }
            destinationLogIndexOperation.initialize();
            logger.info("rebuild index file success.");
        } finally {
            byteBufferPool.recycle(destination);
            Arrays.stream(buffers).forEach(fixedByteBufferPool::recycle);
        }
    }

    public int getLastIncludeIndex() {
        return snapshot.getLastIncludeIndex();
    }

    public int getIndexOfLastLog() {
        return nextIndex - 1;
    }

    /**
     * Discard the local bootstrap log before a singleton node joins a cluster.
     *
     * <p>Singleton mode writes a local no-op at startup. That entry belongs to
     * the singleton history and must not prevent the first AppendEntries from
     * the cluster leader from installing the leader's log at index one. This
     * method is intentionally limited to a node without a snapshot; a snapshot
     * contains state that cannot be discarded by truncating only the log.</p>
     */
    public void resetForClusterBootstrap() {
        if (snapshot.getLastIncludeIndex() > 0) {
            throw new IllegalStateException("cannot reuse a singleton node that already has a snapshot");
        }
        commitIndex = 0;
        logFileMetadataRegion.recordCommitIndex(0);
        logFileMetadataRegion.force();
        logMetadataDirty = false;
        removeAfter(0);
        recentLogs.clear();
        context.discardPendingCommands(0);
        nextIndex = 1;
    }

    public int getTermOfLastLog() {
        if (!logIndexOperation.isEmpty()) {
            return logIndexOperation.getLastLogMetaData().getTerm();
        }
        return snapshot.getLastIncludeTerm();
    }

    public int getTermOfLog(int index) {
        return Optional.ofNullable(logIndexOperation.getLogMetaData(index))
                .orElseThrow(() -> new IncorrectLogIndexNumberException("not found log meta data for index[" + index + "]."))
                .getTerm();
    }

    /**
     * lastLogTerm < context.log().getLastLogTerm() || (lastLogTerm == context.log().getLastLogTerm() && lastLogIndex <
     * context.log().getLastLogIndex()) judge the local log is newer than remote node.
     *
     * @param logIndex last log index of the remote node
     * @param term     last log term of the remote node
     * @return result
     */
    public boolean isNewerThan(int logIndex, int term) {
        int lastLogTerm = getTermOfLastLog();
        return term < lastLogTerm || (term == lastLogTerm && logIndex < getIndexOfLastLog());
    }

    public int pendingLog(Log log) {
        return pendingLog(log, null);
    }

    public int pendingLog(Log log, KeyValuePair keyValue) {
        return pendingLog(log, keyValue, true);
    }

    public int pendingLogDeferred(Log log, KeyValuePair keyValue) {
        return pendingLog(log, keyValue, false);
    }

    private int pendingLog(Log log, KeyValuePair keyValue, boolean forceMetadata) {
        log.setIndex(nextIndex);
        appendDurably(log, keyValue, forceMetadata);
        nextIndex++;
        return log.getIndex();
    }

    /**
     * Append the entries from an AppendEntries request.
     *
     * <p>The old implementation truncated the local suffix before checking
     * whether the incoming entries were actually different.  That is unsafe
     * for delayed/duplicated requests: a request whose {@code prevLogIndex}
     * is in the past could remove a newer, already committed suffix.  Compare
     * the entries first, retain an identical prefix, and only truncate when a
     * real conflict is found.</p>
     *
     * @return the first changed index, zero for an unchanged log, or -1 for a committed conflict
     */
    public int pendingLogs(int index, List<Log> entries) {
        int firstChanged = pendingLogsDeferred(index, entries);
        flushLogMetadata();
        return firstChanged;
    }

    public int pendingLogsDeferred(int index, List<Log> entries) {
        // A heartbeat has no entries and must not truncate the follower's
        // suffix. A delayed or duplicated heartbeat may carry a prevLogIndex
        // older than the follower's commitIndex.
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int expectedIndex = index + 1;
        for (Log log : entries) {
            if (log.getIndex() != expectedIndex) {
                throw new IncorrectLogIndexNumberException(
                        "The index[" + log.getIndex() + "] number of the log is incorrect.");
            }
            expectedIndex++;
        }

        List<Log> existingLogs = range(index + 1, expectedIndex);
        int firstConflictingPosition = 0;
        for (Log existing : existingLogs) {
            Log incoming = entries.get(firstConflictingPosition);
            if (existing.getIndex() != incoming.getIndex() || existing.getTerm() != incoming.getTerm()) {
                break;
            }
            firstConflictingPosition++;
        }

        // The entire request is already present.  Keep any local suffix and
        // do not rewrite the log merely because prevLogIndex is old.
        if (firstConflictingPosition == entries.size()) {
            return 0;
        }

        Log firstConflictingLog = entries.get(firstConflictingPosition);
        if (firstConflictingLog.getIndex() <= commitIndex) {
            logger.warn("reject AppendEntries conflict at committed index[{}], commitIndex[{}]",
                    firstConflictingLog.getIndex(), commitIndex);
            return -1;
        }

        removeAfter(firstConflictingLog.getIndex() - 1);
        // Requests waiting on the replaced suffix will never see their own
        // command applied at that index.
        context.discardPendingCommands(firstConflictingLog.getIndex());
        List<Log> suffix = entries.subList(firstConflictingPosition, entries.size());
        long[] offsets = logOperation.append(suffix);
        logIndexOperation.append(suffix, offsets);
        logFileMetadataRegion.recordLastIndex(suffix.get(suffix.size() - 1).getIndex());
        markLogMetadataDirty();
        for (Log entry : suffix) {
            rememberLog(entry, null);
        }
        nextIndex = suffix.get(suffix.size() - 1).getIndex() + 1;
        logger.debug("update nextIndex[{}]", nextIndex);
        return firstConflictingLog.getIndex();
    }

    private void appendDurably(Log log, KeyValuePair keyValue, boolean forceMetadata) {
        int expectedIndex = getIndexOfLastLog() + 1;
        if (log.getIndex() != expectedIndex) {
            throw new IncorrectLogIndexNumberException(
                    "The index[" + log.getIndex() + "] number of the log is incorrect, expected " + expectedIndex);
        }
        long offset = logOperation.append(log);
        logIndexOperation.append(log, offset);
        logFileMetadataRegion.recordLastIndex(log.getIndex());
        markLogMetadataDirty();
        rememberLog(log, keyValue);
        if (forceMetadata) {
            flushLogMetadata();
        }
    }

    public void flushLogMetadata() {
        if (!logMetadataDirty) {
            return;
        }
        logFileMetadataRegion.force();
        logMetadataDirty = false;
    }

    private void markLogMetadataDirty() {
        logMetadataDirty = true;
    }

    private void removeAfter(int index) {
        if (index < commitIndex) {
            throw new IllegalStateException("cannot truncate committed log at index " + index);
        }
        if (isEmpty() || index >= getIndexOfLastLog()) {
            return;
        }
        logger.warn("remove logs that index > {}.", index);
        int maxLogIndex = logIndexOperation.getMaxIndex();
        invalidateRecentLogsAfter(index);
        if (index <= maxLogIndex) {
            long logOffset = logIndexOperation.getLogOffset(index + 1);
            logOperation.removeAfter(logOffset);
            logIndexOperation.removeAfter(index);
            logFileMetadataRegion.recordLastIndex(index);
            markLogMetadataDirty();
            flushLogMetadata();
        }
        nextIndex = index + 1;
    }

    public boolean checkIndexAndTermIfMatched(int index, int term) {
        logger.debug("checkIndexAndTermIfMatched");
        int lastIncludeIndex = snapshot.getLastIncludeIndex();
        int lastIncludeTerm = snapshot.getLastIncludeTerm();
        if (index < lastIncludeIndex) {
            logger.debug("index[{}] < lastIncludeIndex[{}], unmatched", index, lastIncludeIndex);
            return false;
        }
        if (index == lastIncludeIndex) {
            return term == lastIncludeTerm;
        }
        Log logEntry = getLog(index);
        if (logEntry == null) {
            logger.debug("not found a log for index[{}].", index);
            return false;
        }
        return term == logEntry.getTerm();
    }

    public Message createAppendLogEntriesMessage(int term, Endpoint endpoint, int size) {
        int lastIncludeIndex = snapshot.getLastIncludeIndex();
        int lastIncludeTerm = snapshot.getLastIncludeTerm();
        int endpointNextIndex = endpoint.getNextIndex();
        boolean matchComplete = endpoint.isMatchComplete();
        if (endpointNextIndex <= lastIncludeIndex) {
            logger.debug("endpointNextIndex[{}] <= lastIncludeIndex[{}], failed to create append entries message", endpointNextIndex, lastIncludeIndex);
            return null;
        }
        AppendLogEntriesMessage message = AppendLogEntriesMessage.builder()
                .leaderCommitIndex(commitIndex)
                .term(term)
                .matchComplete(matchComplete)
                .build();
        if (matchComplete) {
            // 只有在matchComplete为true时，才需要发送logs。因为follower的next index还没有匹配上的时候，发送log只会浪费leader的带宽
            // 而不会对follower有帮助。
            message.setLogs(range(endpointNextIndex, endpointNextIndex + size));
        }
        int preIndex = lastIncludeIndex;
        int preTerm = lastIncludeTerm;
        if (endpointNextIndex - 1 > lastIncludeIndex) {
            Log logEntry = getLog(endpointNextIndex - 1);
            if (logEntry == null) {
                logger.debug("not found a log for index[{}], failed to create append entries message", endpointNextIndex - 1);
                return null;
            }
            preIndex = logEntry.getIndex();
            preTerm = logEntry.getTerm();
        }
        message.setPreLogIndex(preIndex);
        message.setPreLogTerm(preTerm);
        return message;
    }

    public Message createInstallSnapshotMessage(int term, long offset, int size) {
        // There is no snapshot to install until the first compaction has
        // completed.  Returning an InstallSnapshotMessage for the initial
        // 0_0 snapshot would make a follower replace a valid state machine
        // with an empty one.
        if (snapshot.getLastIncludeIndex() <= 0) {
            return null;
        }
        return InstallSnapshotMessage.builder().term(term)
                .offset(offset)
                .lastIncludeIndex(snapshot.getLastIncludeIndex())
                .lastIncludeTerm(snapshot.getLastIncludeTerm())
                .chunk(snapshot.read(offset, size))
                .done(offset + size >= snapshot.size())
                .build();
    }

    /**
     * All logs with index less than commitIndex need to be committed.
     *
     * @param newCommitIndex commitIndex
     */
    public void advanceCommitIndex(int newCommitIndex) {
        advanceCommitIndexDeferred(newCommitIndex);
        flushLogMetadata();
    }

    public void advanceCommitIndexDeferred(int newCommitIndex) {
        if (newCommitIndex <= commitIndex) {
            return;
        }
        if (newCommitIndex > getIndexOfLastLog()) {
            throw new IllegalArgumentException("commitIndex exceeds local log: " + newCommitIndex);
        }
        commitIndex = newCommitIndex;
        logFileMetadataRegion.recordCommitIndex(newCommitIndex);
        markLogMetadataDirty();
        logger.debug("commitIndex {}", commitIndex);
    }

    /**
     * Determine whether need to generate a log snapshot
     *
     * @param snapshotGenerateThreshold snapshotGenerateThreshold
     * @return res
     */
    public boolean shouldGenerateSnapshot(int snapshotGenerateThreshold) {
        return !snapshotInstallationInProgress && logOperation.size() >= snapshotGenerateThreshold;
    }

    public boolean isInstalledSnapshot(InstallSnapshotMessage message) {
        if (message == null || message.getChunk() == null) {
            return false;
        }
        long offset = message.getOffset();
        long snapshotSize = snapshot.size();
        return message.isDone()
                && message.getLastIncludeIndex() == snapshot.getLastIncludeIndex()
                && message.getLastIncludeTerm() == snapshot.getLastIncludeTerm()
                && offset >= 0
                && offset <= snapshotSize
                && message.getChunk().length <= snapshotSize - offset
                && offset + message.getChunk().length == snapshotSize;
    }

    /**
     * A snapshot whose last included index is already covered by the installed
     * snapshot or by the commit index cannot be installed again.  The leader
     * only needs to continue with log replication, so the receiver answers the
     * install request as a completed transfer instead of a failure: a failure
     * makes the leader restart the transfer at offset zero forever.
     */
    public boolean isObsoleteSnapshot(InstallSnapshotMessage message) {
        if (message == null || message.getChunk() == null) {
            return false;
        }
        int lastIncludeIndex = message.getLastIncludeIndex();
        return lastIncludeIndex <= snapshot.getLastIncludeIndex() || lastIncludeIndex < commitIndex;
    }

    public long getSnapshotSize() {
        return snapshot.size();
    }

    /**
     * install snapshot file that content from leader
     *
     * @param message InstallSnapshotMessage
     * @return install result
     */
    public boolean installSnapshot(InstallSnapshotMessage message) {
        if (message.getLastIncludeIndex() <= 0) {
            logger.warn("ignore invalid snapshot with lastIncludeIndex[{}]", message.getLastIncludeIndex());
            return false;
        }
        return installSnapshot(message, null);
    }

    /**
     * Install one snapshot chunk and invoke {@code onComplete} after the
     * generated log/snapshot files have been exchanged.  Snapshot exchange is
     * deliberately asynchronous because it performs file I/O, but callers
     * must not apply the snapshot before that exchange has completed: doing so
     * reads the previous snapshot file and can advance {@code lastApplied}
     * while clearing the state machine.
     */
    public boolean installSnapshot(InstallSnapshotMessage message, Runnable onComplete) {
        int lastIncludeIndex = message.getLastIncludeIndex();
        if (lastIncludeIndex <= 0) {
            logger.warn("ignore invalid snapshot with lastIncludeIndex[{}]", lastIncludeIndex);
            return false;
        }
        int lastIncludeTerm = message.getLastIncludeTerm();
        String sourceId = message.getSourceId();
        long offset = message.getOffset();
        byte[] chunk = message.getChunk();
        if (sourceId == null || chunk == null) {
            throw new IllegalArgumentException("snapshot source and chunk must not be null");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("snapshot offset must not be negative");
        }

        // A snapshot dump and an incoming snapshot share the generating
        // metadata slot.  Do not let them use it at the same time.
        if (context.getStateMachine().isGenerating()) {
            logger.debug("snapshot installation is deferred while a local snapshot is being generated");
            return false;
        }

        // A lost response for the final chunk can make the leader resend an
        // already installed snapshot.  Treat it as an idempotent success
        // instead of appending the final chunk a second time.
        if (isInstalledSnapshot(message)) {
            return true;
        }

        // if the lastIncludeIndex <= old snapshot index, this message is
        // expired.  The exact completed-snapshot retry was handled above.
        if (lastIncludeIndex <= snapshot.getLastIncludeIndex()) {
            throw new UnsupportedOperationException("the InstallSnapshotMessage is expired");
        }

        // A snapshot below the local commit point cannot be installed: it
        // would roll back already committed state.  This can happen when an
        // old snapshot request is retried after the follower has progressed.
        if (lastIncludeIndex < commitIndex) {
            throw new UnsupportedOperationException(String.format(
                    "the snapshot index[%d] is below commitIndex[%d]", lastIncludeIndex, commitIndex));
        }

        if (snapshotInstallationCompleting) {
            // Keep the leader at the final offset while the queued completion
            // task switches files. Returning false would reset it to offset 0.
            boolean duplicateFinalChunk = message.isDone()
                    && sourceId.equals(snapshotBuilder.getSnapshotSource())
                    && lastIncludeIndex == snapshotBuilder.getLastIncludeIndex()
                    && lastIncludeTerm == snapshotBuilder.getLastIncludeTerm()
                    && offset + chunk.length == snapshotBuilder.getInstallOffset();
            return duplicateFinalChunk;
        }

        if (offset == 0L) {
            snapshotBuilder.setBaseInfo(lastIncludeIndex, lastIncludeTerm, sourceId);
            snapshotInstallationInProgress = true;
        } else if (!snapshotInstallationInProgress
                || !sourceId.equals(snapshotBuilder.getSnapshotSource())
                || lastIncludeIndex != snapshotBuilder.getLastIncludeIndex()
                || lastIncludeTerm != snapshotBuilder.getLastIncludeTerm()) {
            throw new IllegalArgumentException("the snapshot identity has changed, receive a message that offset!=0.");
        }
        long expectedOffset = snapshotBuilder.getInstallOffset();
        if (offset != expectedOffset) {
            throw new IllegalArgumentException(String.format("the offset[%d] is unmatched. expect %d", offset, expectedOffset));
        }
        snapshotBuilder.append(chunk);
        if (message.isDone()) {
            snapshotInstallationCompleting = true;
            completeBuildingSnapshot(snapshotBuilder, lastIncludeTerm, lastIncludeIndex, onComplete);
        }
        return true;
    }

    public void completeBuildingSnapshot(SnapshotBuilder snapshotBuilder, int lastIncludeTerm, int lastIncludeIndex) {
        completeBuildingSnapshot(snapshotBuilder, lastIncludeTerm, lastIncludeIndex, null);
    }

    private void completeBuildingSnapshot(SnapshotBuilder snapshotBuilder, int lastIncludeTerm,
                                          int lastIncludeIndex, Runnable onComplete) {
        boolean installingSnapshot = snapshotBuilder == this.snapshotBuilder;
        if (context.isClosed()) {
            finishSnapshotOperation(installingSnapshot);
            return;
        }
        try {
            context.getExecutor().execute(() -> {
            boolean completed = false;
            try {
                snapshotBuilder.complete();
                File generatingLogFile = FileConstant.newLogFile(base, lastIncludeIndex, lastIncludeTerm);
                File generatingLogIndexFile = FileConstant.newLogIndexFile(base, lastIncludeIndex, lastIncludeTerm);
                prepareGeneratingLogFiles(generatingLogFile, generatingLogIndexFile);
                Log boundaryLog = getLog(lastIncludeIndex);
                boolean boundaryMatches = boundaryLog != null && boundaryLog.getTerm() == lastIncludeTerm;
                if (!installingSnapshot && !boundaryMatches) {
                    // The local snapshot dump became obsolete while the
                    // state machine was being serialized.  Do not compact a
                    // suffix whose boundary no longer matches the dump.
                    return;
                }
                boolean retainSuffix = boundaryMatches;
                long offset = retainSuffix ? logIndexOperation.getLogOffset(lastIncludeIndex + 1) : -1L;
                int oldLastIndex = getIndexOfLastLog();
                int resultingLastIndex = offset == -1L ? lastIncludeIndex : oldLastIndex;
                int resultingCommitIndex = Math.max(commitIndex, lastIncludeIndex);
                if (resultingCommitIndex > resultingLastIndex) {
                    throw new IllegalStateException(String.format(
                            "resulting commitIndex[%d] exceeds lastIndex[%d]",
                            resultingCommitIndex, resultingLastIndex));
                }
                LogOperation oldLogOperation = this.logOperation;
                LogOperation newLogOperation;
                LogIndexOperation oldLogIndexOperation = this.logIndexOperation;
                LogIndexOperation newLogIndexOperation;
                ServerProperties properties = context.getProperties();
                if (properties.isSynLogFlush()) {
                    newLogOperation = new SyncLogFile(generatingLogFile, byteBufferPool, generatingLogFileMetadataRegion);
                } else {
                    newLogOperation = new AsyncLogFile(generatingLogFile, properties, fixedByteBufferPool, generatingLogFileMetadataRegion);
                }
                if (offset != -1L) {
                    // Keep the suffix after the snapshot boundary.
                    oldLogOperation.transferTo(offset, newLogOperation);
                }
                // 需要先把file size、last index、commit index，记录到generatingLogFileMetadataRegion
                generatingLogFileMetadataRegion.recordLastIndex(resultingLastIndex);
                generatingLogFileMetadataRegion.recordCommitIndex(resultingCommitIndex);
                generatingLogFileMetadataRegion.force();
                if (properties.isSynLogFlush()) {
                    newLogIndexOperation = new SyncLogIndexFile(generatingLogIndexFile, generatingLogIndexFileMetadataRegion,
                            byteBufferPool, lastIncludeIndex);
                } else {
                    newLogIndexOperation = new AsyncLogIndexFile(generatingLogIndexFile, properties, fixedByteBufferPool,
                            lastIncludeIndex, generatingLogIndexFileMetadataRegion);
                }
                if (!newLogOperation.isEmpty()) {
                    rebuildIndexFile(newLogOperation, newLogIndexOperation);
                }
                // Close candidates before rename. This forces asynchronous
                // writes and keeps promotion portable to platforms that do
                // not allow renaming an open file.
                newLogOperation.close();
                newLogIndexOperation.close();

                promoteSnapshotFiles(snapshotBuilder.getFile(), generatingLogFile, generatingLogIndexFile,
                        lastIncludeIndex, lastIncludeTerm);
                // All three replacement files are durable and visible before
                // the snapshot header makes them the recovery target.
                beginSnapshotMetadataCommit();
                snapshotBuilder.commit();

                // The generating headers remain intact until both formal
                // headers are durable. Startup can replay these copies after
                // a crash because the snapshot header is the commit point.
                logFileMetadataRegion.copyFrom(generatingLogFileMetadataRegion);
                logIndexFileMetadataRegion.copyFrom(generatingLogIndexFileMetadataRegion);
                clearGeneratingMetadata();
                File newLogFile = FileConstant.getLogFile(base, lastIncludeIndex, lastIncludeTerm);
                File newLogIndexFile = FileConstant.getLogIndexFile(base, lastIncludeIndex, lastIncludeTerm);
                if (properties.isSynLogFlush()) {
                    newLogOperation = new SyncLogFile(newLogFile, byteBufferPool, logFileMetadataRegion);
                    newLogIndexOperation = new SyncLogIndexFile(newLogIndexFile, logIndexFileMetadataRegion,
                            byteBufferPool, lastIncludeIndex);
                } else {
                    newLogOperation = new AsyncLogFile(newLogFile, properties, fixedByteBufferPool, logFileMetadataRegion);
                    newLogIndexOperation = new AsyncLogIndexFile(newLogIndexFile, properties, fixedByteBufferPool,
                            lastIncludeIndex, logIndexFileMetadataRegion);
                }
                this.logOperation = newLogOperation;
                nextIndex = resultingLastIndex + 1;
                this.logIndexOperation = newLogIndexOperation;
                commitIndex = resultingCommitIndex;
                recentLogs.clear();
                logMetadataDirty = false;
                closeOperation(oldLogOperation::close);
                closeOperation(oldLogIndexOperation::close);
                Snapshot oldSnapshot = this.snapshot;
                this.snapshot = new Snapshot(FileConstant.getSnapshotFile(base, lastIncludeIndex, lastIncludeTerm),
                        snapshotFileMetadataRegion, byteBufferPool);
                oldSnapshot.close();
                completed = true;
            } catch (RuntimeException e) {
                // The task runs on a thread pool, so an escaping exception is
                // only visible to the default uncaught-exception handler.  Log
                // it here and let the finally block release the builder.
                logger.error("failed to finish building snapshot[lastIncludeIndex={}]", lastIncludeIndex, e);
            } finally {
                finishSnapshotOperation(installingSnapshot);
                if (completed && onComplete != null && !context.isClosed()) {
                    onComplete.run();
                }
            }
            });
        } catch (RejectedExecutionException e) {
            finishSnapshotOperation(installingSnapshot);
        }
    }

    /**
     * Close a replaced file handle off the core thread when possible.  The
     * snapshot queue is bounded, so a rejection must fall back to closing here
     * instead of leaving the handle open.
     */
    private void closeOperation(Runnable closeTask) {
        try {
            context.getSubTaskExecutor().execute(closeTask);
        } catch (RejectedExecutionException e) {
            closeQuietly(closeTask);
        }
    }

    private void closeQuietly(Runnable closeTask) {
        try {
            closeTask.run();
        } catch (RuntimeException e) {
            logger.warn("failed to close a replaced log file.", e);
        }
    }

    private void finishSnapshotOperation(boolean installingSnapshot) {
        if (installingSnapshot) {
            snapshotInstallationInProgress = false;
            snapshotInstallationCompleting = false;
        } else {
            context.getStateMachine().stopGenerating();
        }
    }

    private void prepareGeneratingLogFiles(File generatingLogFile, File generatingLogIndexFile) {
        try {
            Files.deleteIfExists(generatingLogFile.toPath());
            Files.deleteIfExists(generatingLogIndexFile.toPath());
        } catch (IOException e) {
            throw new OperateFileException("failed to reset generated log files.", e);
        }
        generatingLogFileMetadataRegion.clear();
        generatingLogIndexFileMetadataRegion.clear();
    }

    private void clearGeneratingMetadata() {
        // The formal snapshot/log/index headers are durable at this point.
        // Clear the rollback record before clearing the generation marker: a
        // crash in between must continue the new generation, never restore
        // the old snapshot descriptor.
        previousSnapshotFileMetadataRegion.clear();
        previousSnapshotFileMetadataRegion.force();
        generatingSnapshotFileMetadataRegion.clear();
        generatingSnapshotFileMetadataRegion.force();
        generatingLogFileMetadataRegion.clear();
        generatingLogFileMetadataRegion.force();
        generatingLogIndexFileMetadataRegion.clear();
        generatingLogIndexFileMetadataRegion.force();
    }

    private void beginSnapshotMetadataCommit() {
        long oldSnapshotSize = snapshotFileMetadataRegion.getFileSize();
        previousSnapshotFileMetadataRegion.recordLastIncludeIndex(snapshotFileMetadataRegion.getLastIncludeIndex());
        previousSnapshotFileMetadataRegion.recordLastIncludeTerm(snapshotFileMetadataRegion.getLastIncludeTerm());
        previousSnapshotFileMetadataRegion.recordFileSize(-oldSnapshotSize - 1);
        previousSnapshotFileMetadataRegion.force();
    }

    private void promoteSnapshotFiles(File generatingSnapshotFile, File generatingLogFile, File generatingLogIndexFile,
                                      int lastIncludeIndex, int lastIncludeTerm) {
        try {
            promoteFile(generatingSnapshotFile,
                    FileConstant.getSnapshotFile(base, lastIncludeIndex, lastIncludeTerm));
            promoteFile(generatingLogFile,
                    FileConstant.getLogFile(base, lastIncludeIndex, lastIncludeTerm));
            promoteFile(generatingLogIndexFile,
                    FileConstant.getLogIndexFile(base, lastIncludeIndex, lastIncludeTerm));
        } catch (IOException e) {
            throw new OperateFileException("failed to promote generated snapshot files.", e);
        }
    }

    private void promoteFile(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public Log getLog(int index) {
        if (isEmpty()) {
            logger.debug("log collection is empty.");
            return null;
        }
        long minLogIndex = logIndexOperation.getMinIndex();
        if (index < minLogIndex) {
            logger.debug("index[{}] < minEntryIndex[{}]", index, minLogIndex);
            return null;
        }
        int lastLogIndex = getIndexOfLastLog();
        if (index > lastLogIndex) {
            logger.debug("index[{}] > lastLogIndex[{}]", index, lastLogIndex);
            return null;
        }
        int maxLogIndex = logIndexOperation.getMaxIndex();
        if (index > maxLogIndex) {
            logger.debug("index[{}] > maxEntryIndex[{}].", index, maxLogIndex);
            return null;
        }
        RecentLog recent = recentLogs.get(index);
        if (recent != null && recent.log().getIndex() == index) {
            return recent.log();
        }
        return logOperation.getLog(logIndexOperation.getLogOffset(index), logIndexOperation.getLogOffset(index + 1));
    }

    public KeyValuePair getCachedKeyValuePair(Log log) {
        RecentLog recent = recentLogs.get(log.getIndex());
        if (recent != null && recent.log() == log) {
            return recent.keyValue();
        }
        return null;
    }

    private void rememberLog(Log log, KeyValuePair keyValue) {
        recentLogs.put(log.getIndex(), new RecentLog(log, keyValue));
    }

    private boolean isRecentLog(int index) {
        RecentLog recent = recentLogs.get(index);
        return recent != null && recent.log().getIndex() == index;
    }

    private void invalidateRecentLogsAfter(int index) {
        recentLogs.keySet().removeIf(cachedIndex -> cachedIndex > index);
    }

    private record RecentLog(Log log, KeyValuePair keyValue) {
    }

    /**
     * Find the log list from the {@param from} position to the {@param to} position, but this list does not contain the {@param
     * to} position
     *
     * @param from start index
     * @param to   end index
     * @return result list
     */
    public List<Log> range(int from, int to) {
        if (isEmpty()) {
            logger.debug("log collection is empty.");
            return Collections.emptyList();
        }
        from = Math.max(logIndexOperation.getMinIndex(), from);
        to = Math.min(to, getIndexOfLastLog() + 1);
        if (from >= to) {
            logger.debug("empty log range from[{}] to[{}]", from, to);
            return Collections.emptyList();
        }
        logger.debug("sublist from {} to {}", from, to);
        List<Log> res = new ArrayList<>(to - from);
        int maxLogIndex = logIndexOperation.getMaxIndex();
        if (from > maxLogIndex) {
            return Collections.emptyList();
        }
        int cursor = from;
        while (cursor < to) {
            RecentLog recent = recentLogs.get(cursor);
            if (recent != null && recent.log().getIndex() == cursor) {
                res.add(recent.log());
                cursor++;
                continue;
            }
            int runStart = cursor;
            while (cursor < to && !isRecentLog(cursor)) {
                cursor++;
            }
            int runEnd = Math.min(cursor, maxLogIndex + 1);
            if (runStart < runEnd && !loadRangeFromFile(runStart, runEnd, res)) {
                return Collections.emptyList();
            }
        }
        return res;
    }

    private boolean loadRangeFromFile(int from, int to, List<Log> res) {
        long start = logIndexOperation.getLogOffset(from);
        if (start == -1L) {
            logger.debug("can't find logIndex at index[{}]", from);
            return false;
        }
        long end;
        int maxLogIndex = logIndexOperation.getMaxIndex();
        if (to <= maxLogIndex) {
            end = logIndexOperation.getLogOffset(to);
            if (end == -1L) {
                logger.debug("can't find logIndex at index[{}]", to);
                return false;
            }
        } else {
            end = logOperation.size();
        }
        logOperation.loadLogsIntoList(start, end, res);
        return true;
    }

    public ByteBuffer getSnapshotData() {
        return snapshot.read();
    }

    public boolean isEmpty() {
        return logOperation.isEmpty() && logIndexOperation.isEmpty();
    }

    public void close() {
        logOperation.close();
        snapshot.close();
        logIndexOperation.close();
        logFileMetadataRegion.force();
        generatingLogFileMetadataRegion.force();
        logIndexFileMetadataRegion.force();
        generatingLogIndexFileMetadataRegion.force();
        snapshotFileMetadataRegion.force();
        generatingSnapshotFileMetadataRegion.force();
        previousSnapshotFileMetadataRegion.force();
    }

}
