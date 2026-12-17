package cn.ttplatform.wh.data;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.StateMachine;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.index.LogIndexFileMetadataRegion;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFileMetadataRegion;
import cn.ttplatform.wh.data.log.LogFactory;
import cn.ttplatform.wh.data.snapshot.SnapshotBuilder;
import cn.ttplatform.wh.data.snapshot.SnapshotFileMetadataRegion;
import cn.ttplatform.wh.support.DirectByteBufferPool;
import cn.ttplatform.wh.support.FixedSizeLinkedBufferPool;
import cn.ttplatform.wh.group.Cluster;
import cn.ttplatform.wh.group.Endpoint;
import cn.ttplatform.wh.support.Message;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DataManagerTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    DataManager dataManager;

    @Before
    public void setUp() throws Exception {
        Path base = temporaryFolder.newFolder("raft-data").toPath();
        ServerProperties properties = new ServerProperties();
        properties.setBase(base.toFile());
        GlobalContext context = GlobalContext.builder().properties(properties)
            .byteBufferPool(new DirectByteBufferPool(10, 1024 * 1024, 16 * 1024 * 1024)).build();
        Cluster cluster = new Cluster(context);
        context.setCluster(cluster);
        dataManager = new DataManager(context);
    }
    @Test
    public void getLastIncludeIndex() {
        Assert.assertEquals(0, dataManager.getLastIncludeIndex());
    }

    @Test
    public void shouldReadPaddedSyncLogsAcrossSingleAndBatchAppends() throws Exception {
        ServerProperties properties = new ServerProperties();
        properties.setBase(temporaryFolder.newFolder("sync-range"));
        properties.setSynLogFlush(true);
        GlobalContext context = GlobalContext.builder().properties(properties)
                .byteBufferPool(new DirectByteBufferPool(10, 1024, 4096)).build();
        DataManager manager = new DataManager(context);
        try {
            byte[] singleCommand = {1};
            byte[] batchCommand = {2, 3, 4};
            manager.pendingLog(LogFactory.createEntry(Log.SET, 1, 0, singleCommand));
            List<Log> batch = List.of(
                    LogFactory.createEntry(Log.SET, 1, 2, batchCommand),
                    LogFactory.createEntry(Log.NO_OP_TYPE, 1, 3, new byte[0]));
            manager.pendingLogs(1, batch);

            List<Log> logs = manager.range(1, 4);
            Assert.assertEquals(List.of(1, 2, 3), logs.stream().map(Log::getIndex).toList());
            Assert.assertArrayEquals(singleCommand, logs.getFirst().getCommand());
            Assert.assertArrayEquals(batchCommand, logs.get(1).getCommand());
            Assert.assertEquals(Log.NO_OP_TYPE, manager.getLog(3).getType());
            Assert.assertEquals(2, manager.range(1, 3).size());

            Assert.assertEquals(0, manager.pendingLogs(1, batch));
            manager.advanceCommitIndex(2);
            Log replacement = LogFactory.createEntry(Log.NO_OP_TYPE, 2, 3, new byte[0]);
            Assert.assertEquals(3, manager.pendingLogs(1, List.of(batch.getFirst(), replacement)));
            Assert.assertEquals(List.of(1, 1, 2), manager.range(1, 4).stream().map(Log::getTerm).toList());
            Assert.assertEquals(-1, manager.pendingLogs(1, List.of(
                    LogFactory.createEntry(Log.SET, 2, 2, batchCommand), replacement)));
            Assert.assertEquals(List.of(1, 1, 2), manager.range(1, 4).stream().map(Log::getTerm).toList());
        } finally {
            manager.close();
        }
    }

    @Test
    public void shouldCacheRecentLogsAndParsedSetValueUntilReplaced() {
        KeyValuePair pair = new KeyValuePair("recent-key", "recent-value");
        Log first = LogFactory.createEntry(Log.SET, 1, 0, new byte[]{1, 2, 3});
        Assert.assertEquals(1, dataManager.pendingLogDeferred(first, pair));
        Assert.assertSame(first, dataManager.getLog(1));
        Assert.assertSame(first, dataManager.range(1, 2).getFirst());
        Assert.assertSame(pair, dataManager.getCachedKeyValuePair(first));

        dataManager.advanceCommitIndexDeferred(1);
        dataManager.flushLogMetadata();
        Assert.assertEquals(1, dataManager.getCommitIndex());

        Log replacement = LogFactory.createEntry(Log.NO_OP_TYPE, 2, 2, new byte[0]);
        Assert.assertEquals(2, dataManager.pendingLogs(1, List.of(replacement)));
        Assert.assertSame(replacement, dataManager.getLog(2));
        Assert.assertSame(first, dataManager.range(1, 3).get(0));
        Assert.assertSame(replacement, dataManager.range(1, 3).get(1));
        Assert.assertNull(dataManager.getCachedKeyValuePair(replacement));
    }

    @Test
    public void getIndexOfLastLog() {
        Assert.assertEquals(0, dataManager.getIndexOfLastLog());
    }

    @Test
    public void getTermOfLastLog() {
        Assert.assertEquals(0, dataManager.getTermOfLastLog());
    }

    @Test
    public void getTermOfLog() {
        dataManager.pendingLog(LogFactory.createEntry(0, 1, 1, new byte[0]));
        Assert.assertEquals(1, dataManager.getTermOfLog(1));
    }

    @Test
    public void isNewerThan() {
        dataManager.pendingLog(LogFactory.createEntry(0, 1, 1, new byte[0]));
        dataManager.pendingLog(LogFactory.createEntry(0, 1, 2, new byte[0]));
        Assert.assertTrue(dataManager.isNewerThan(1, 1));
    }

    public void pendingLogs() {
        int count = 10000;
        List<Log> logs = new ArrayList<>(count);
        IntStream.range(1, count + 1).forEach(index -> {
            logs.add(LogFactory.createEntry(0, 1, index, new byte[0]));
        });
        dataManager.pendingLogs(0, logs);
    }

    @Test
    public void checkIndexAndTermIfMatched() {
        pendingLogs();
        Assert.assertTrue(dataManager.checkIndexAndTermIfMatched(1, 1));
        Assert.assertFalse(dataManager.checkIndexAndTermIfMatched(10001, 1));
    }

    @Test
    public void createAppendLogEntriesMessage() {
        pendingLogs();
        Endpoint endpoint = new Endpoint("b,localhost,1111,2222");
        Message message = dataManager.createAppendLogEntriesMessage(1, endpoint, 100);
        Assert.assertNull(message);
        endpoint.setNextIndex(1);
        message = dataManager.createAppendLogEntriesMessage(1, endpoint, 100);
        Assert.assertNotNull(message);
    }

    @Test
    public void shouldSelectSnapshotRecordedInFormalMetadata() throws Exception {
        File base = temporaryFolder.newFolder("snapshot-selection");
        File formalSnapshot = FileConstant.getSnapshotFile(base, 2, 1);
        File unrelatedNewerSnapshot = FileConstant.getSnapshotFile(base, 3, 1);
        Assert.assertTrue(formalSnapshot.createNewFile());
        Assert.assertTrue(unrelatedNewerSnapshot.createNewFile());

        // The metadata file must be in the same directory as the files it
        // governs, exactly as it is in a real data directory.
        File sameDirectoryMetadata = new File(base, FileConstant.METADATA_FILE_NAME);
        SnapshotFileMetadataRegion sameDirectoryRegion = new SnapshotFileMetadataRegion(sameDirectoryMetadata);
        sameDirectoryRegion.recordLastIncludeIndex(2);
        sameDirectoryRegion.recordLastIncludeTerm(1);
        sameDirectoryRegion.force();

        Assert.assertEquals(formalSnapshot, FileConstant.getLatestSnapshotFile(base));
    }

    @Test
    public void shouldCommitSnapshotMetadataOnlyAfterSnapshotDataIsCompleted() throws Exception {
        File base = temporaryFolder.newFolder("snapshot-builder");
        File metadataFile = new File(base, FileConstant.METADATA_FILE_NAME);
        SnapshotFileMetadataRegion formal = new SnapshotFileMetadataRegion(metadataFile);
        SnapshotFileMetadataRegion generating = new SnapshotFileMetadataRegion(metadataFile,
                FileConstant.GENERATING_SNAPSHOT_FILE_HEADER_SPACE_POSITION,
                FileConstant.GENERATING_SNAPSHOT_FILE_HEADER_SPACE_SIZE);
        SnapshotBuilder builder = new SnapshotBuilder(base, new DirectByteBufferPool(2, 1024, 4096), formal, generating);
        builder.setBaseInfo(3, 2, "leader");
        builder.append(new byte[]{1, 2, 3});
        builder.complete();

        Assert.assertEquals(0, formal.getLastIncludeIndex());
        builder.commit();
        Assert.assertEquals(3, formal.getLastIncludeIndex());
        Assert.assertEquals(2, formal.getLastIncludeTerm());
        Assert.assertEquals(3, formal.getFileSize());
        Assert.assertTrue(builder.getFile().getName().endsWith(".snapshot.tmp"));
    }

    @Test
    public void shouldRecoverDerivedMetadataAfterSnapshotCommit() throws Exception {
        File base = temporaryFolder.newFolder("snapshot-metadata-recovery");
        File metadataFile = new File(base, FileConstant.METADATA_FILE_NAME);
        SnapshotFileMetadataRegion formalSnapshot = FileConstant.getSnapshotFileMetadataRegion(metadataFile);
        SnapshotFileMetadataRegion generatingSnapshot =
                FileConstant.getGeneratingSnapshotFileMetadataRegion(metadataFile);
        LogFileMetadataRegion formalLog = FileConstant.getLogFileMetadataRegion(metadataFile);
        LogFileMetadataRegion generatingLog = FileConstant.getGeneratingLogFileMetadataRegion(metadataFile);
        LogIndexFileMetadataRegion formalIndex = FileConstant.getLogIndexFileMetadataRegion(metadataFile);
        LogIndexFileMetadataRegion generatingIndex = FileConstant.getGeneratingLogIndexFileMetadataRegion(metadataFile);

        File snapshotFile = FileConstant.getSnapshotFile(base, 3, 2);
        Assert.assertTrue(snapshotFile.createNewFile());
        Assert.assertTrue(FileConstant.newLogFile(base, 3, 2).createNewFile());
        Assert.assertTrue(FileConstant.newLogIndexFile(base, 3, 2).createNewFile());

        formalSnapshot.recordLastIncludeIndex(3);
        formalSnapshot.recordLastIncludeTerm(2);
        formalSnapshot.force();
        generatingSnapshot.recordLastIncludeIndex(3);
        generatingSnapshot.recordLastIncludeTerm(2);
        generatingSnapshot.force();

        // Simulate a crash immediately after the snapshot commit point. The
        // formal log headers still describe the previous generation.
        formalLog.recordLastIndex(9);
        formalLog.recordCommitIndex(7);
        formalLog.force();
        formalIndex.recordFileSize(40);
        formalIndex.force();
        generatingLog.recordLastIndex(3);
        generatingLog.recordCommitIndex(3);
        generatingLog.force();
        generatingIndex.force();

        ServerProperties properties = new ServerProperties();
        properties.setBase(base);
        properties.setSynLogFlush(true);
        GlobalContext context = GlobalContext.builder().properties(properties)
                .byteBufferPool(new DirectByteBufferPool(10, 1024, 4096)).build();
        context.setCluster(new Cluster(context));
        DataManager recovered = new DataManager(context);

        Assert.assertEquals(3, recovered.getLastIncludeIndex());
        Assert.assertEquals(3, recovered.getCommitIndex());
        Assert.assertEquals(3, recovered.getIndexOfLastLog());
        SnapshotFileMetadataRegion recoveredGeneratingSnapshot =
                FileConstant.getGeneratingSnapshotFileMetadataRegion(metadataFile);
        LogFileMetadataRegion recoveredGeneratingLog = FileConstant.getGeneratingLogFileMetadataRegion(metadataFile);
        LogIndexFileMetadataRegion recoveredGeneratingIndex =
                FileConstant.getGeneratingLogIndexFileMetadataRegion(metadataFile);
        Assert.assertEquals(0, recoveredGeneratingSnapshot.getLastIncludeIndex());
        Assert.assertEquals(0, recoveredGeneratingLog.getLastIndex());
        Assert.assertEquals(0, recoveredGeneratingIndex.getFileSize());
        recovered.close();
        Assert.assertFalse(FileConstant.newLogFile(base, 3, 2).exists());
        Assert.assertFalse(FileConstant.newLogIndexFile(base, 3, 2).exists());
    }

    @Test
    public void shouldRestorePreviousSnapshotMetadataAfterPartialCommit() throws Exception {
        File base = temporaryFolder.newFolder("snapshot-metadata-rollback");
        File metadataFile = new File(base, FileConstant.METADATA_FILE_NAME);
        SnapshotFileMetadataRegion formal = FileConstant.getSnapshotFileMetadataRegion(metadataFile);
        SnapshotFileMetadataRegion generating = FileConstant.getGeneratingSnapshotFileMetadataRegion(metadataFile);
        SnapshotFileMetadataRegion previous = FileConstant.getPreviousSnapshotFileMetadataRegion(metadataFile);
        Assert.assertTrue(FileConstant.getSnapshotFile(base, 2, 1).createNewFile());

        formal.recordLastIncludeIndex(2);
        formal.recordLastIncludeTerm(1);
        formal.force();
        // This is the durable rollback record written before the formal
        // descriptor is changed. A crash interrupted the new commit below.
        previous.recordLastIncludeIndex(2);
        previous.recordLastIncludeTerm(1);
        previous.recordFileSize(-1L);
        previous.force();
        generating.recordFileSize(3);
        generating.recordLastIncludeIndex(3);
        generating.recordLastIncludeTerm(2);
        generating.force();
        formal.recordLastIncludeIndex(3);
        formal.recordLastIncludeTerm(2);
        formal.force();

        ServerProperties properties = new ServerProperties();
        properties.setBase(base);
        properties.setSynLogFlush(true);
        GlobalContext context = GlobalContext.builder().properties(properties)
                .byteBufferPool(new DirectByteBufferPool(10, 1024, 4096)).build();
        context.setCluster(new Cluster(context));
        DataManager recovered = new DataManager(context);

        Assert.assertEquals(2, recovered.getLastIncludeIndex());
        Assert.assertEquals(1, FileConstant.getSnapshotFileMetadataRegion(metadataFile).getLastIncludeTerm());
        Assert.assertEquals(0, FileConstant.getPreviousSnapshotFileMetadataRegion(metadataFile).getFileSize());
        recovered.close();
    }

    @Test
    public void shouldRetainCommittedSuffixWhenCompletingSnapshot() throws Exception {
        File base = temporaryFolder.newFolder("snapshot-suffix");
        ServerProperties properties = new ServerProperties();
        properties.setBase(base);
        properties.setSynLogFlush(true);
        DirectByteBufferPool bufferPool = new DirectByteBufferPool(10, 1024, 4096);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>());
        ThreadPoolExecutor subTaskExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>());
        StateMachine stateMachine = new StateMachine(new FixedSizeLinkedBufferPool(2));
        GlobalContext context = GlobalContext.builder()
                .properties(properties)
                .byteBufferPool(bufferPool)
                .executor(executor)
                .subTaskExecutor(subTaskExecutor)
                .stateMachine(stateMachine)
                .build();
        context.setCluster(new Cluster(context));
        DataManager manager = new DataManager(context);
        manager.pendingLog(LogFactory.createEntry(0, 1, 0, new byte[0]));
        manager.pendingLog(LogFactory.createEntry(0, 1, 0, new byte[0]));
        manager.pendingLog(LogFactory.createEntry(0, 1, 0, new byte[0]));
        manager.advanceCommitIndex(3);

        SnapshotBuilder builder = new SnapshotBuilder(base, bufferPool, manager.getSnapshotFileMetadataRegion(),
                manager.getGeneratingSnapshotFileMetadataRegion());
        builder.setBaseInfo(2, 1, "local");
        builder.append(new byte[]{1, 2, 3});
        stateMachine.startGenerating();
        manager.completeBuildingSnapshot(builder, 1, 2);

        executor.shutdown();
        Assert.assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        subTaskExecutor.shutdown();
        Assert.assertTrue(subTaskExecutor.awaitTermination(5, TimeUnit.SECONDS));

        Assert.assertEquals(2, manager.getLastIncludeIndex());
        Assert.assertTrue(manager.range(1, 2).isEmpty());
        Assert.assertEquals(3, manager.getCommitIndex());
        Assert.assertEquals(3, manager.getIndexOfLastLog());
        Assert.assertNotNull(manager.getLog(3));
        Assert.assertFalse(stateMachine.isGenerating());
        manager.close();
    }

//    @Test
//    public void advanceCommitIndex() {
//        pendingLogs();
//        Assert.assertTrue(logManager.advanceCommitIndex(100, 1));
//    }

//    @Test
//    public void installSnapshot() {
//        int count = 1000000;
//        byte[] bytes = new byte[count];
//        IntStream.range(0, count).forEach(index -> bytes[index] = 1);
//        InstallSnapshotMessage message = InstallSnapshotMessage.builder().term(1).chunk(bytes).lastIncludeIndex(1).lastIncludeTerm(1)
//            .done(false).sourceId("a").offset(0L).build();
//        Assert.assertTrue(logManager.installSnapshot(message));
//    }

    @Test
    public void getLog() {
        pendingLogs();
        Assert.assertEquals(1, dataManager.getLog(1).getIndex());
    }

    @Test
    public void range() {
        pendingLogs();
        dataManager.range(1, 5000);
    }

}
