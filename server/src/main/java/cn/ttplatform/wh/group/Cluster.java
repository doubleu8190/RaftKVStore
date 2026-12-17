package cn.ttplatform.wh.group;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.support.Pool;
import io.protostuff.LinkedBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * @author Wang Hao
 * @date 2020/6/30 下午9:46
 */
@Slf4j
public class Cluster {

    private final String selfId;
    private final NewConfigSerializer newConfigFactory;
    private final OldNewConfigSerializer oldNewConfigFactory;
    private final Map<String, Endpoint> endpointMap;
    private Map<String, Endpoint> newConfigMap;
    @Getter
    @Setter
    private volatile Phase phase;
    @Getter
    @Setter
    private volatile int logSynCompleteState;

    public Cluster(GlobalContext context) {
        Set<Endpoint> endpoints = initClusterEndpoints(context.getProperties());
        this.endpointMap = buildMap(endpoints);
        this.newConfigMap = new HashMap<>();
        this.selfId = context.getProperties().getNodeId();
        this.phase = Phase.STABLE;
        Pool<LinkedBuffer> linkedBufferPool = context.getLinkedBufferPool();
        this.newConfigFactory = new NewConfigSerializer(linkedBufferPool);
        this.oldNewConfigFactory = new OldNewConfigSerializer(linkedBufferPool);
    }

    private Set<Endpoint> initClusterEndpoints(ServerProperties properties) {
        String clusterInfo = properties.getClusterInfo();
        if (clusterInfo == null || clusterInfo.isEmpty()) {
            return Collections.emptySet();
        }
        return Arrays.stream(clusterInfo.split(" ")).map(Endpoint::new).collect(Collectors.toSet());
    }

    /**
     * When a node becomes the new leader, this method must be executed to reset the log replication status of the follower
     *
     * @param initLeftEdge  left edge
     * @param initRightEdge right edge
     */
    public synchronized Map<String, Endpoint> getNewConfigMap() {
        return new HashMap<>(newConfigMap);
    }

    public synchronized void setNewConfigMap(Map<String, Endpoint> newConfigMap) {
        this.newConfigMap = new HashMap<>(newConfigMap);
    }

    public synchronized void clearNewConfig() {
        newConfigMap.clear();
    }

    public synchronized void resetReplicationStates(int initLeftEdge, int initRightEdge) {
        endpointMap.forEach((id, endpoint) -> endpoint.resetReplicationState(initLeftEdge, initRightEdge));
        if (phase != Phase.STABLE) {
            newConfigMap.forEach((id, endpoint) -> endpoint.resetReplicationState(initLeftEdge, initRightEdge));
        }
    }

    private Map<String, Endpoint> buildMap(Collection<Endpoint> endpoints) {
        Map<String, Endpoint> map = new HashMap<>((int) (endpoints.size() / 0.75f + 1));
        endpoints.forEach(endpoint -> map.put(endpoint.getNodeId(), endpoint));
        return map;
    }

    public synchronized Endpoint find(String nodeId) {
        if (phase == Phase.STABLE) {
            return endpointMap.get(nodeId);
        }
        if (phase == Phase.OLD_NEW || phase == Phase.NEW) {
            return newConfigMap.getOrDefault(nodeId, endpointMap.get(nodeId));
        }
        return endpointMap.getOrDefault(nodeId, newConfigMap.get(nodeId));
    }

    public synchronized Endpoint findFromOldConfig(String nodeId) {
        return endpointMap.get(nodeId);
    }

    public synchronized String getOldConfigStr() {
        return formatConfig(endpointMap.values());
    }

    public synchronized String getNewConfigStr() {
        return formatConfig(newConfigMap.values());
    }

    public synchronized int getOldConfigSize() {
        return endpointMap.size();
    }

    public synchronized int getNewConfigSize() {
        return newConfigMap.size();
    }

    public synchronized boolean inNewConfig(String nodeId) {
        return newConfigMap.containsKey(nodeId);
    }

    public synchronized boolean inOldConfig(String nodeId) {
        return endpointMap.containsKey(nodeId);
    }

    public synchronized boolean isVoter(String nodeId) {
        return switch (phase) {
            case STABLE, SYNCING -> inOldConfig(nodeId);
            case OLD_NEW -> inOldConfig(nodeId) || inNewConfig(nodeId);
            case NEW -> inNewConfig(nodeId);
        };
    }

    public synchronized boolean hasVotingMajority(int oldVotes, int newVotes) {
        boolean oldMajority = oldVotes > getOldConfigSize() / 2;
        boolean newMajority = newVotes > getNewConfigSize() / 2;
        return switch (phase) {
            case STABLE, SYNCING -> oldMajority;
            case OLD_NEW -> oldMajority && newMajority;
            case NEW -> newMajority;
        };
    }

    public synchronized boolean hasReplicationQuorum(Predicate<Endpoint> acknowledged) {
        int oldVotes = 0;
        for (Map.Entry<String, Endpoint> entry : endpointMap.entrySet()) {
            if (selfId.equals(entry.getKey()) || acknowledged.test(entry.getValue())) {
                oldVotes++;
            }
        }
        int newVotes = 0;
        for (Map.Entry<String, Endpoint> entry : newConfigMap.entrySet()) {
            if (selfId.equals(entry.getKey()) || acknowledged.test(entry.getValue())) {
                newVotes++;
            }
        }
        return hasVotingMajority(oldVotes, newVotes);
    }

    public synchronized void exchangeConfig() {
        endpointMap.clear();
        endpointMap.putAll(newConfigMap);
        newConfigMap.clear();
    }

    public synchronized boolean syncingCompleted() {
        for (Entry<String, Endpoint> entry : newConfigMap.entrySet()) {
            String nodeId = entry.getKey();
            // Existing members keep their replication state from the current
            // term and are not the target of this phase.  Requiring them to
            // reach the sync index makes the change stall whenever one of them
            // is unreachable, although only the new members must catch up.
            if (selfId.equals(nodeId) || endpointMap.containsKey(nodeId)) {
                continue;
            }
            if (entry.getValue().getMatchIndex() < logSynCompleteState) {
                log.info("log syn is uncompleted, node is {}, logSynCompleteState is {}.", entry, logSynCompleteState);
                return false;
            }
        }
        return true;
    }

    public synchronized List<Endpoint> getAllEndpointExceptSelf() {
        List<Endpoint> result = new ArrayList<>();
        endpointMap.forEach((id, endpoint) -> {
            if (!selfId.equals(id)) {
                result.add(find(id));
            }
        });
        if (phase != Phase.STABLE) {
            newConfigMap.forEach((id, endpoint) -> {
                if (!selfId.equals(id) && !endpointMap.containsKey(id)) {
                    result.add(endpoint);
                }
            });
        }
        return result;
    }

    public synchronized List<EndpointMetaData> getAllEndpointMetaData() {
        List<EndpointMetaData> result = new ArrayList<>();
        endpointMap.forEach((id, endpoint) -> result.add(endpoint.getMetaData()));
        return result;
    }

    public synchronized int getNewCommitIndexFromNewConfig() {
        return getNewCommitIndexFrom(newConfigMap);
    }

    public synchronized int getNewCommitIndexFromOldConfig() {
        return getNewCommitIndexFrom(endpointMap);
    }

    public synchronized int getNewCommitIndexFrom(Map<String, Endpoint> endpointMap) {
        List<Endpoint> endpoints = new ArrayList<>(endpointMap.size());
        endpointMap.forEach((id, endpoint) -> {
            if (!selfId.equals(id)) {
                // An overlapping voter backs both sides with the same replication progress.
                endpoints.add(endpointMap == this.endpointMap && phase == Phase.OLD_NEW
                        ? newConfigMap.getOrDefault(id, endpoint) : endpoint);
            }
        });
        int quorumSize = endpointMap.size() / 2 + 1;
        int localVotes = endpointMap.containsKey(selfId) ? 1 : 0;
        int requiredFollowerVotes = quorumSize - localVotes;
        if (requiredFollowerVotes <= 0) {
            // GlobalContext caps this value at the local last-log index.
            return Integer.MAX_VALUE;
        }
        if (requiredFollowerVotes > endpoints.size()) {
            return 0;
        }
        // After sorting from small to large according to matchIndex, take the
        // lowest matchIndex among the followers that complete the quorum. The
        // followers with the largest matchIndex values are the ones that vote
        // for the candidate commit index. For a three-node cluster the leader
        // needs one follower, so this is the largest follower matchIndex, not
        // the smallest one.
        Collections.sort(endpoints);
        return endpoints.get(endpoints.size() - requiredFollowerVotes).getMatchIndex();
    }

    /**
     * Install the old side of a committed joint configuration.
     *
     * <p>A newly bootstrapped node initially knows only the leader and itself.
     * Once it receives the joint configuration log, its old configuration must
     * be replaced by the old set carried in that log; retaining the bootstrap
     * pair would make quorum calculations and the next configuration incorrect.</p>
     */
    public synchronized void replaceOldConfig(Set<EndpointMetaData> metaData) {
        Map<String, Endpoint> replacement = new HashMap<>();
        if (metaData != null) {
            metaData.forEach(endpointMetaData -> {
                Endpoint endpoint = endpointMap.get(endpointMetaData.getNodeId());
                if (endpoint == null) {
                    endpoint = new Endpoint(endpointMetaData);
                } else {
                    endpoint.setMetaData(endpointMetaData);
                }
                replacement.put(endpointMetaData.getNodeId(), endpoint);
            });
        }
        endpointMap.clear();
        endpointMap.putAll(replacement);
    }


    public OldNewConfig createOldNewConfig(byte[] config) {
        return oldNewConfigFactory.deserialize(config, config.length);
    }

    public NewConfig createNewConfig(byte[] config) {
        return newConfigFactory.deserialize(config, config.length);
    }

    public synchronized byte[] getOldNewConfigBytes() {
        Set<EndpointMetaData> oldConfigs = new HashSet<>(endpointMap.size());
        endpointMap.forEach((id, endpoint) -> oldConfigs.add(endpoint.getMetaData()));
        Set<EndpointMetaData> newConfigs = new HashSet<>(newConfigMap.size());
        newConfigMap.forEach((id, endpoint) -> newConfigs.add(endpoint.getMetaData()));
        OldNewConfig oldNewConfig = new OldNewConfig(oldConfigs, newConfigs);
        return oldNewConfigFactory.serialize(oldNewConfig);
    }

    public synchronized byte[] getStableConfigBytes() {
        return newConfigFactory.serialize(new NewConfig(getAllEndpointMetaData()));
    }

    public synchronized byte[] getNewConfigBytes() {
        List<EndpointMetaData> newConfigs = new ArrayList<>(newConfigMap.size());
        newConfigMap.forEach((id, endpoint) -> newConfigs.add(endpoint.getMetaData()));
        NewConfig newConfig = new NewConfig(newConfigs);
        return newConfigFactory.serialize(newConfig);
    }

    private String formatConfig(Collection<Endpoint> endpoints) {
        return endpoints.stream()
            .map(Endpoint::getMetaData)
            .sorted((left, right) -> left.getNodeId().compareTo(right.getNodeId()))
            .map(EndpointMetaData::toString)
            .collect(Collectors.joining(" "));
    }

}
