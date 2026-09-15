package cn.ttplatform.wh.integration.support;

import cn.ttplatform.wh.Node;
import java.util.List;

/**
 * Produces a compact diagnostic snapshot for integration-test failures.
 *
 * <p>Waiting for a Raft condition is timing-sensitive. Keeping every node's
 * state in the assertion message makes a failed run useful without a second
 * reproduction.</p>
 */
public final class ClusterDumper {

    private ClusterDumper() {
    }

    public static String dump(List<Node> nodes) {
        StringBuilder builder = new StringBuilder();
        for (Node node : nodes) {
            if (node == null) {
                builder.append("\n<null node>");
                continue;
            }
            String role = node.getRole() == null || node.getRole().getType() == null
                ? "<not-started>"
                : node.getRole().getType().toString();
            int term = node.getRole() == null ? -1 : node.getTerm();
            builder.append(String.format(
                "%n%s: started=%s, role=%s, term=%d, commitIndex=%d, "
                    + "lastIncludedIndex=%d, nextIndex=%d, lastLogIndex=%d, applied=%d",
                node.getSelfId(), node.isStart(), role, term,
                node.getContext().getDataManager().getCommitIndex(),
                node.getContext().getDataManager().getLastIncludeIndex(),
                node.getContext().getDataManager().getNextIndex(),
                node.getContext().getDataManager().getIndexOfLastLog(),
                node.getContext().getStateMachine().getApplied()));
        }
        return builder.toString();
    }
}
