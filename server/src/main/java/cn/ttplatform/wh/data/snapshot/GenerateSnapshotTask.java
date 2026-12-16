package cn.ttplatform.wh.data.snapshot;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.StateMachine;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.exception.OperateFileException;
import lombok.extern.slf4j.Slf4j;

/**
 * @author Wang Hao
 * @date 2021/5/30 23:53
 */
@Slf4j
public class GenerateSnapshotTask implements Runnable {

    private final GlobalContext context;
    private final int lastIncludeIndex;
    private final Log configuration;
    private final SnapshotBuilder snapshotBuilder;

    public GenerateSnapshotTask(GlobalContext context, int lastIncludeIndex, Log configuration) {
        this.context = context;
        this.lastIncludeIndex = lastIncludeIndex;
        this.configuration = configuration;
        DataManager dataManager = context.getDataManager();
        this.snapshotBuilder = new SnapshotBuilder(context.getProperties().getBase(), context.getByteBufferPool(),
                dataManager.getSnapshotFileMetadataRegion(), dataManager.getGeneratingSnapshotFileMetadataRegion());
    }

    @Override
    public void run() {
        log.info("log file size more than SnapshotGenerateThreshold then generate snapshot");
        StateMachine stateMachine = context.getStateMachine();
        DataManager dataManager = context.getDataManager();
        // Snapshot generation is asynchronous.  A follower can be installing
        // a newer snapshot while this task is waiting in the sub-task queue;
        // in that case the captured index has already been compacted and its
        // log term no longer exists.  Treat the task as obsolete instead of
        // failing the worker (and leaving StateMachine.generating=true).
        if (context.isClosed() || lastIncludeIndex <= dataManager.getLastIncludeIndex()) {
            stateMachine.stopGenerating();
            return;
        }
        Log lastLog = dataManager.getLog(lastIncludeIndex);
        if (lastLog == null) {
            log.debug("skip obsolete snapshot task at index {}", lastIncludeIndex);
            stateMachine.stopGenerating();
            return;
        }
        byte[] snapshotData = stateMachine.generateSnapshotData();
        log.info("had generated snapshot data, size is {}.", snapshotData.length);
        if (context.isClosed()) {
            stateMachine.stopGenerating();
            return;
        }
        try {
            int lastIncludeTerm = lastLog.getTerm();
            snapshotBuilder.setBaseInfo(lastIncludeIndex, lastIncludeTerm, context.getNode().getSelfId());
            if (configuration != null) {
                snapshotBuilder.append(Snapshot.configurationHeader(configuration));
            }
            snapshotBuilder.append(snapshotData);
            dataManager.completeBuildingSnapshot(snapshotBuilder, lastIncludeTerm, lastIncludeIndex);
            log.info("generate snapshot that contains {} bytes lastIncludeIndex is {} and lastIncludeTerm is {}",
                    snapshotData.length, lastIncludeIndex, lastIncludeTerm);
        } catch (OperateFileException e) {
            log.error("generate snapshot failed, error detail is {}.", e.getMessage());
            stateMachine.stopGenerating();
            throw e;
        }
    }

}
