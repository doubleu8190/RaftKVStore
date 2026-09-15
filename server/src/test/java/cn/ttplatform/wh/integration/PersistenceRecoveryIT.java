package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.data.FileConstant;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.integration.support.TestCluster;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Recovery checks that exercise the durable log/index metadata boundary. */
public class PersistenceRecoveryIT {

    private static final int BASE_CLIENT_PORT = 18800;
    private static final int BASE_CONNECTOR_PORT = 18900;
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private List<Node> nodes;

    @After
    public void tearDown() {
        if (nodes != null) {
            nodes.forEach(Node::stop);
        }
    }

    @Test
    public void shouldRebuildMissingIndexAfterRestart() throws IOException {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        write(leader, "rebuild-index", "before-corruption");
        awaitAllStateValues(nodes, "rebuild-index", "before-corruption", WAIT);

        Node target = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        target.stop();
        Path base = target.getProperties().getBase().toPath();
        Files.delete(FileConstant.getMatchedLogIndexFile(
            FileConstant.getLatestSnapshotFile(base.toFile()).getPath()).toPath());

        Node recovered = TestCluster.restartNode(target);
        nodes.set(nodes.indexOf(target), recovered);
        assertEquals("before-corruption", recovered.getContext().getStateMachine().get("rebuild-index"));
        assertTrue(recovered.getContext().getDataManager().getIndexOfLastLog() >= 1);

        write(leader, "rebuild-index-after", "ok");
        awaitAllStateValues(nodes, "rebuild-index-after", "ok", WAIT);
    }

    @Test
    public void shouldClampCommitIndexWhenMetadataIsAheadOfTheLog() throws IOException {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        write(leader, "commit-boundary", "durable");
        awaitAllStateValues(nodes, "commit-boundary", "durable", WAIT);

        Node target = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        target.stop();
        Path base = target.getProperties().getBase().toPath();
        Path metadata = base.resolve(FileConstant.METADATA_FILE_NAME);
        try (RandomAccessFile file = new RandomAccessFile(metadata.toFile(), "rw")) {
            file.seek(FileConstant.LOG_FILE_HEADER_SPACE_POSITION + Integer.BYTES * 2L);
            file.writeInt(100_000);
        }

        Node recovered = TestCluster.restartNode(target);
        nodes.set(nodes.indexOf(target), recovered);
        assertTrue(recovered.getContext().getDataManager().getCommitIndex()
            <= recovered.getContext().getDataManager().getIndexOfLastLog());
        assertEquals("durable", recovered.getContext().getStateMachine().get("commit-boundary"));
    }

    @Test
    public void shouldRecoverAfterLogIsTruncatedAtRecordBoundary() throws IOException {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        write(leader, "truncate-before", "present");
        write(leader, "truncate-tail", "remove");
        awaitAllStateValues(nodes, "truncate-tail", "remove", WAIT);

        Node target = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        int lastIndex = target.getContext().getDataManager().getIndexOfLastLog();
        Log tail = target.getContext().getDataManager().getLog(lastIndex);
        target.stop();
        Path base = target.getProperties().getBase().toPath();
        Path logFile = FileConstant.getMatchedLogFile(
            FileConstant.getLatestSnapshotFile(base.toFile()).getPath()).toPath();
        try (RandomAccessFile file = new RandomAccessFile(logFile.toFile(), "rw")) {
            file.setLength(file.length() - encodedLogLength(tail));
        }

        Node recovered = TestCluster.restartNode(target);
        nodes.set(nodes.indexOf(target), recovered);
        assertEquals("present", recovered.getContext().getStateMachine().get("truncate-before"));
        assertEquals(null, recovered.getContext().getStateMachine().get("truncate-tail"));
        assertTrue(recovered.getContext().getDataManager().getIndexOfLastLog() < lastIndex);

    }

    @Test
    public void shouldRejectCorruptNodeStateMetadata() throws IOException {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node target = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        target.stop();
        Path metadata = target.getProperties().getBase().toPath().resolve(FileConstant.METADATA_FILE_NAME);
        try (RandomAccessFile file = new RandomAccessFile(metadata.toFile(), "rw")) {
            file.seek(FileConstant.NODE_STATE_SPACE_POSITION);
            file.writeInt(FileConstant.NODE_STATE_SPACE_SIZE + 1);
        }

        try {
            TestCluster.restartNode(target);
        } catch (OperateFileException expected) {
            return;
        }
        throw new AssertionError("corrupt NodeState metadata must reject startup");
    }

    private static void write(Node leader, String key, String value) {
        RaftKVClient client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            assertTrue(client.setSync(key, value, 5, TimeUnit.SECONDS));
        } finally {
            client.close();
        }
    }

    private static int encodedLogLength(Log log) {
        byte[] command = log.getCommand();
        int contentLength = command == null ? 0 : command.length + Integer.BYTES;
        if (contentLength % Integer.BYTES != 0) {
            contentLength = Integer.BYTES * (contentLength / Integer.BYTES + 1);
        }
        return Log.HEADER_BYTES + contentLength;
    }
}
