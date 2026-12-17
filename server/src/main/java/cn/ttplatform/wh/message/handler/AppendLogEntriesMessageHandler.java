package cn.ttplatform.wh.message.handler;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.constant.DistributableType;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.exception.IncorrectLogIndexNumberException;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.AppendLogEntriesResultMessage;
import cn.ttplatform.wh.role.Follower;
import cn.ttplatform.wh.role.Role;
import cn.ttplatform.wh.role.RoleType;
import cn.ttplatform.wh.support.AbstractDistributableHandler;
import cn.ttplatform.wh.support.Distributable;
import lombok.extern.slf4j.Slf4j;

/**
 * @author Wang Hao
 * @date 2021/2/17 0:22
 */
@Slf4j
public class AppendLogEntriesMessageHandler extends AbstractDistributableHandler {

    public AppendLogEntriesMessageHandler(GlobalContext context) {
        super(context);
    }

    @Override
    public int getHandlerType() {
        return DistributableType.APPEND_LOG_ENTRIES;
    }

    @Override
    public void doHandleInClusterMode(Distributable distributable) {
        AppendLogEntriesMessage message = (AppendLogEntriesMessage) distributable;
        try {
            context.sendMessage(process(message), message.getSourceId());
        } catch (IncorrectLogIndexNumberException e) {
            log.warn(e.getMessage());
        }
    }

    private AppendLogEntriesResultMessage process(AppendLogEntriesMessage message) {
        if (message.getReadRound() > 0 && (message.getLogs() == null || message.getLogs().isEmpty())) {
            return processReadProbe(message);
        }
        int term = message.getTerm();
        Role role = context.getNode().getRole();
        int currentTerm = role.getTerm();
        if (term < currentTerm) {
            log.info("receive append entries message with term {}, current term is {}, ignore", term, currentTerm);
            return result(message, currentTerm, false, 0);
        }
        if (role.getType() == RoleType.LEADER && term == currentTerm) {
            log.warn("receive append entries message from another leader {}, step down to follower", message.getSourceId());
        }
        Node node = context.getNode();
        String newLeaderId = message.getSourceId();
        context.rememberLeaderEndpoint(newLeaderId, term);
        // 需要记录下当前的voteTo，避免因为网络分区的情况下给其他leader投票，出现重复投票的情况
        String voteTo = null;
        if (node.getTerm() == term) {
            if (node.isFollower()) {
                voteTo = ((Follower) node.getRole()).getVoteTo();
            } else if (node.isCandidate()) {
                voteTo = node.getSelfId();
            }
        }
        node.changeToFollower(term, newLeaderId, voteTo, 0, 0, System.currentTimeMillis());

        DataManager dataManager = context.getDataManager();
        int preLogIndex = message.getPreLogIndex();
        boolean checkIndexAndTermIfMatched = dataManager.checkIndexAndTermIfMatched(preLogIndex, message.getPreLogTerm());
        if (checkIndexAndTermIfMatched && !message.isMatchComplete()) {
            return result(message, term, true, 0);
        }
        if (checkIndexAndTermIfMatched) {
            log.debug("checkIndexAndTerm Matched");
            int firstChangedIndex = dataManager.pendingLogsDeferred(preLogIndex, message.getLogs());
            if (firstChangedIndex < 0) {
                return result(message, term, false, 0);
            }
            if (firstChangedIndex > 0) {
                context.updateConfigurationAfterAppend(firstChangedIndex, message.getLogs());
            }
            int indexOfLastNewEntry = message.getLastIndex();
            int newCommitIndex = Math.min(indexOfLastNewEntry, message.getLeaderCommitIndex());
            boolean advanced = context.canAdvanceCommitIndex(newCommitIndex, term);
            if (advanced) {
                dataManager.advanceCommitIndexDeferred(newCommitIndex);
            }
            dataManager.flushLogMetadata();
            if (advanced) {
                context.advanceLastApplied(newCommitIndex);
            }
            return result(message, term, true, 0);
        }
        return result(message, term, false, nextIndexHint(dataManager, preLogIndex));
    }

    private AppendLogEntriesResultMessage processReadProbe(AppendLogEntriesMessage message) {
        int term = message.getTerm();
        Node node = context.getNode();
        RoleType roleType = node.getRole().getType();
        int currentTerm = node.getRole().getTerm();
        if (term < currentTerm) {
            log.debug("receive read probe with term {}, current term is {}, ignore", term, currentTerm);
            return AppendLogEntriesResultMessage.builder().term(currentTerm).success(false)
                    .readRound(message.getReadRound()).readProbe(true).build();
        }
        if (roleType == RoleType.LEADER && term == currentTerm) {
            log.debug("receive read probe from another leader {}, step down", message.getSourceId());
        }
        String voteTo = null;
        if (node.getTerm() == term) {
            if (node.isFollower()) {
                voteTo = ((Follower) node.getRole()).getVoteTo();
            } else if (node.isCandidate()) {
                voteTo = node.getSelfId();
            }
        }
        node.changeToFollower(term, message.getSourceId(), voteTo, 0, 0, System.currentTimeMillis());
        return AppendLogEntriesResultMessage.builder().term(term).success(true)
                .readRound(message.getReadRound()).readProbe(true).build();
    }

    private AppendLogEntriesResultMessage result(AppendLogEntriesMessage message, int term,
                                                 boolean success, int nextIndexHint) {
        return AppendLogEntriesResultMessage.builder()
                .term(term)
                .lastLogIndex(message.getLastIndex())
                .success(success)
                .nextIndexHint(nextIndexHint)
                .readRound(message.getReadRound())
                .build();
    }

    private int nextIndexHint(DataManager dataManager, int preLogIndex) {
        int lastIncludeIndex = dataManager.getLastIncludeIndex();
        if (preLogIndex < lastIncludeIndex) {
            return lastIncludeIndex + 1;
        }
        if (preLogIndex == lastIncludeIndex) {
            return -1;
        }
        int localLastIndex = dataManager.getIndexOfLastLog();
        return preLogIndex > localLastIndex ? localLastIndex + 1 : 0;
    }

}
