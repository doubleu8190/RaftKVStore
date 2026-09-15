package cn.ttplatform.wh.data;

import static cn.ttplatform.wh.data.FileConstant.METADATA_FILE_NAME;

import cn.ttplatform.wh.GlobalContext;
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
import cn.ttplatform.wh.group.Endpoint;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.InstallSnapshotMessage;
import cn.ttplatform.wh.support.FixedSizeDirectByteBufferPool;
import cn.ttplatform.wh.support.Message;
import cn.ttplatform.wh.support.Pool;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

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
    private final Logger logger = LoggerFactory.getLogger(DataManager.class);
    private final Pool<ByteBuffer> byteBufferPool;
    private final Pool<ByteBuffer> fixedByteBufferPool;
    private final GlobalContext context;
    private final File base;

    private LogOperation logOperation;
    private final LogFileMetadataRegion logFileMetadataRegion;
    private final LogFileMetadataRegion generatingLogFileMetadataRegion;

    private Snapshot snapshot;
    @Getter
    private final SnapshotFileMetadataRegion snapshotFileMetadataRegion;

    private final SnapshotBuilder snapshotBuilder;
    @Getter
    private final SnapshotFileMetadataRegion generatingSnapshotFileMetadataRegion;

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

        this.base = properties.getBase();
        File metaFile = new File(base, METADATA_FILE_NAME);
        this.logFileMetadataRegion = FileConstant.getLogFileMetadataRegion(metaFile);
        this.generatingLogFileMetadataRegion = FileConstant.getGeneratingLogFileMetadataRegion(metaFile);
        this.snapshotFileMetadataRegion = FileConstant.getSnapshotFileMetadataRegion(metaFile);
        this.generatingSnapshotFileMetadataRegion = FileConstant.getGeneratingSnapshotFileMetadataRegion(metaFile);
        this.logIndexFileMetadataRegion = FileConstant.getLogIndexFileMetadataRegion(metaFile);
        this.generatingLogIndexFileMetadataRegion = FileConstant.getGeneratingLogIndexFileMetadataRegion(metaFile);

        File latestSnapshotFile = FileConstant.getLatestSnapshotFile(base);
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
        ByteBuffer[] buffers = logOperation.read();
        ByteBuffer destination = byteBufferPool.allocate(MAX_CHUNK_SIZE);
        try {
            int position = 0;
            int blockSize = buffers[0].capacity();
            int fileSize = (int) logOperation.size();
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
                logIndexOperation.append(destination);
                destination.clear();
            }
            logIndexOperation.initialize();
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
        removeAfter(0);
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
        log.setIndex(nextIndex);
        appendDurably(log);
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
     * @return {@code false} when the request conflicts with a committed entry
     *         and therefore must be rejected by the follower
     */
    public boolean pendingLogs(int index, List<Log> entries) {
        // A heartbeat has no entries and must not truncate the follower's
        // suffix. A delayed or duplicated heartbeat may carry a prevLogIndex
        // older than the follower's commitIndex.
        if (entries == null || entries.isEmpty()) {
            return true;
        }
        int expectedIndex = index + 1;
        for (Log log : entries) {
            if (log.getIndex() != expectedIndex) {
                throw new IncorrectLogIndexNumberException(
                        "The index[" + log.getIndex() + "] number of the log is incorrect.");
            }
            expectedIndex++;
        }

        int firstConflictingPosition = -1;
        for (int position = 0; position < entries.size(); position++) {
            Log incoming = entries.get(position);
            Log existing = getLog(incoming.getIndex());
            if (existing == null || existing.getTerm() != incoming.getTerm()) {
                firstConflictingPosition = position;
                break;
            }
        }

        // The entire request is already present.  Keep any local suffix and
        // do not rewrite the log merely because prevLogIndex is old.
        if (firstConflictingPosition < 0) {
            return true;
        }

        Log firstConflictingLog = entries.get(firstConflictingPosition);
        if (firstConflictingLog.getIndex() <= commitIndex) {
            logger.warn("reject AppendEntries conflict at committed index[{}], commitIndex[{}]",
                    firstConflictingLog.getIndex(), commitIndex);
            return false;
        }

        removeAfter(firstConflictingLog.getIndex() - 1);
        List<Log> suffix = entries.subList(firstConflictingPosition, entries.size());
        long[] offsets = logOperation.append(suffix);
        logIndexOperation.append(suffix, offsets);
        logFileMetadataRegion.recordLastIndex(suffix.get(suffix.size() - 1).getIndex());
        logFileMetadataRegion.force();
        nextIndex = suffix.get(suffix.size() - 1).getIndex() + 1;
        logger.debug("update nextIndex[{}]", nextIndex);
        return true;
    }

    private void appendDurably(Log log) {
        int expectedIndex = getIndexOfLastLog() + 1;
        if (log.getIndex() != expectedIndex) {
            throw new IncorrectLogIndexNumberException(
                    "The index[" + log.getIndex() + "] number of the log is incorrect, expected " + expectedIndex);
        }
        long offset = logOperation.append(log);
        logIndexOperation.append(log, offset);
        logFileMetadataRegion.recordLastIndex(log.getIndex());
        logFileMetadataRegion.force();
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
        if (index <= maxLogIndex) {
            long logOffset = logIndexOperation.getLogOffset(index + 1);
            logOperation.removeAfter(logOffset);
            logIndexOperation.removeAfter(index);
            logFileMetadataRegion.recordLastIndex(index);
            logFileMetadataRegion.force();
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
        if (newCommitIndex <= commitIndex) {
            return;
        }
        if (newCommitIndex > getIndexOfLastLog()) {
            throw new IllegalArgumentException("commitIndex exceeds local log: " + newCommitIndex);
        }
        commitIndex = newCommitIndex;
        logFileMetadataRegion.recordCommitIndex(newCommitIndex);
        logFileMetadataRegion.force();
        logger.info("commitIndex {}", commitIndex);
    }

    /**
     * Determine whether need to generate a log snapshot
     *
     * @param snapshotGenerateThreshold snapshotGenerateThreshold
     * @return res
     */
    public boolean shouldGenerateSnapshot(int snapshotGenerateThreshold) {
        return logOperation.size() >= snapshotGenerateThreshold;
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
        // if the lastIncludeIndex < oldGeneration.getLastIncludeIndex() means this message is an expired messages.
        // need to prevent repeated consumption of expired messages
        if (lastIncludeIndex <= snapshot.getLastIncludeIndex() && lastIncludeIndex != 0) {
            throw new UnsupportedOperationException("the InstallSnapshotMessage is expired");
        }
        int lastIncludeTerm = message.getLastIncludeTerm();
        String sourceId = message.getSourceId();
        long offset = message.getOffset();
        if (offset == 0L) {
            snapshotBuilder.setBaseInfo(lastIncludeIndex, lastIncludeTerm, sourceId);
        }
        long expectedOffset = snapshotBuilder.getInstallOffset();
        if (!sourceId.equals(snapshotBuilder.getSnapshotSource())) {
            throw new IllegalArgumentException("the snapshotSource has changed, receive a message that offset!=0.");
        }
        if (offset != expectedOffset) {
            throw new IllegalArgumentException(String.format("the offset[%d] is unmatched. expect %d", offset, expectedOffset));
        }
        snapshotBuilder.append(message.getChunk());
        if (message.isDone()) {
            completeBuildingSnapshot(snapshotBuilder, lastIncludeTerm, lastIncludeIndex, onComplete);
            commitIndex = Math.max(commitIndex, lastIncludeIndex);
            logFileMetadataRegion.recordCommitIndex(commitIndex);
            logFileMetadataRegion.force();
        }
        return true;
    }

    public void completeBuildingSnapshot(SnapshotBuilder snapshotBuilder, int lastIncludeTerm, int lastIncludeIndex) {
        completeBuildingSnapshot(snapshotBuilder, lastIncludeTerm, lastIncludeIndex, null);
    }

    private void completeBuildingSnapshot(SnapshotBuilder snapshotBuilder, int lastIncludeTerm,
                                          int lastIncludeIndex, Runnable onComplete) {
        if (context.isClosed()) {
            context.getStateMachine().stopGenerating();
            return;
        }
        try {
            context.getExecutor().execute(() -> {
            boolean completed = false;
            try {
                snapshotBuilder.complete();
                snapshot = new Snapshot(snapshotBuilder.getFile(), snapshotFileMetadataRegion, byteBufferPool);
                File newLogFile = FileConstant.newLogFile(base, lastIncludeIndex, lastIncludeTerm);
                File newLogIndexFile = FileConstant.newLogIndexFile(base, lastIncludeIndex, lastIncludeTerm);
                long offset = logIndexOperation.getLogOffset(lastIncludeIndex + 1);
                int oldLastIndex = getIndexOfLastLog();
                int resultingLastIndex = offset == -1L ? lastIncludeIndex : oldLastIndex;
                int resultingCommitIndex = Math.max(commitIndex, lastIncludeIndex);
                LogOperation oldLogOperation = this.logOperation;
                LogOperation newLogOperation;
                LogIndexOperation oldLogIndexOperation = this.logIndexOperation;
                LogIndexOperation newLogIndexOperation;
                ServerProperties properties = context.getProperties();
                if (properties.isSynLogFlush()) {
                    newLogOperation = new SyncLogFile(newLogFile, byteBufferPool, generatingLogFileMetadataRegion);
                } else {
                    newLogOperation = new AsyncLogFile(newLogFile, properties, fixedByteBufferPool, generatingLogFileMetadataRegion);
                }
                if (offset != -1L) {
                    // Keep the suffix after the snapshot boundary.
                    oldLogOperation.transferTo(offset, newLogOperation);
                }
                // 需要先把file size、last index、commit index，记录到generatingLogFileMetadataRegion
                generatingLogFileMetadataRegion.recordLastIndex(resultingLastIndex);
                generatingLogFileMetadataRegion.recordCommitIndex(resultingCommitIndex);
                generatingLogFileMetadataRegion.force();
                // 将generatingLogFileMetadataRegion中的内容转移到logFileMetadataRegion中，并替换newLogOperation中的logFileMetadataRegion
                newLogOperation.exchangeLogFileMetadataRegion(logFileMetadataRegion);
                this.logOperation = newLogOperation;
                nextIndex = resultingLastIndex + 1;
                ThreadPoolExecutor subTaskExecutor = context.getSubTaskExecutor();
                subTaskExecutor.execute(oldLogOperation::close);
                subTaskExecutor.execute(oldLogIndexOperation::close);
                if (properties.isSynLogFlush()) {
                    newLogIndexOperation = new SyncLogIndexFile(newLogIndexFile, generatingLogIndexFileMetadataRegion,
                            byteBufferPool, snapshot.getLastIncludeIndex());
                } else {
                    newLogIndexOperation = new AsyncLogIndexFile(newLogIndexFile, properties, fixedByteBufferPool,
                            snapshot.getLastIncludeIndex(), generatingLogIndexFileMetadataRegion);
                }
                // 这里不需要更新generatingLogIndexFileMetadataRegion，因为此时新的logIndexFile还没写入内容
                // 只需要替换newLogIndexOperation中的logIndexFileMetadataRegion即可，通过rebuildIndexFile可以修正Metadata
                newLogIndexOperation.exchangeLogFileMetadataRegion(logIndexFileMetadataRegion);
                this.logIndexOperation = newLogIndexOperation;
                if (!logOperation.isEmpty() && logIndexOperation.isEmpty()) {
                    rebuildIndexFile();
                }
                completed = true;
            } finally {
                context.getStateMachine().stopGenerating();
                if (completed && onComplete != null && !context.isClosed()) {
                    onComplete.run();
                }
            }
            });
        } catch (RejectedExecutionException e) {
            context.getStateMachine().stopGenerating();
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
        return logOperation.getLog(logIndexOperation.getLogOffset(index), logIndexOperation.getLogOffset(index + 1));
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
        int lastIndex = getIndexOfLastLog();
        if (from >= to || from > lastIndex) {
            logger.debug("invalid from[{}] and to[{}], lastIndex[{}]", from, to, lastIndex);
            return Collections.emptyList();
        }
        from = Math.max(logIndexOperation.getMinIndex(), from);
        to = Math.min(to, lastIndex + 1);
        logger.debug("sublist from {} to {}", from, to);
        List<Log> res = new ArrayList<>(to - from);
        int maxLogIndex = logIndexOperation.getMaxIndex();
        if (from > maxLogIndex) {
            return Collections.emptyList();
        }
        long start = logIndexOperation.getLogOffset(from);
        if (start == -1L) {
            logger.debug("can't find logIndex at index[{}]", from);
            return Collections.emptyList();
        }
        long end;
        if (to <= maxLogIndex) {
            end = logIndexOperation.getLogOffset(to);
            if (end == -1L) {
                logger.debug("can't find logIndex at index[{}]", to);
                return Collections.emptyList();
            }
        } else {
            end = logOperation.size();
        }
        logOperation.loadLogsIntoList(start, end, res);
        return res;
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
    }

}
