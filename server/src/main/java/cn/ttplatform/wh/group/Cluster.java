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
    @Setter
    @Getter
    private Map<String, Endpoint> newConfigMap;
    @Setter
    @Getter
    private Phase phase;
    @Setter
    @Getter
    private int logSynCompleteState;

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
    public void resetReplicationStates(int initLeftEdge, int initRightEdge) {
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

    public Endpoint find(String nodeId) {
        if (phase == Phase.STABLE) {
            return endpointMap.get(nodeId);
        }
        if (phase == Phase.OLD_NEW || phase == Phase.NEW) {
            return newConfigMap.getOrDefault(nodeId, endpointMap.get(nodeId));
        }
        return endpointMap.getOrDefault(nodeId, newConfigMap.get(nodeId));
    }

    public Endpoint findFromOldConfig(String nodeId) {
        return endpointMap.get(nodeId);
    }

    public String getOldConfigStr() {
        return formatConfig(endpointMap.values());
    }

    public String getNewConfigStr() {
        return formatConfig(newConfigMap.values());
    }

    public int getOldConfigSize() {
        return endpointMap.size();
    }

    public int getNewConfigSize() {
        return newConfigMap.size();
    }

    public boolean inNewConfig(String nodeId) {
        return newConfigMap.containsKey(nodeId);
    }

    public boolean inOldConfig(String nodeId) {
        return endpointMap.containsKey(nodeId);
    }

    public boolean isVoter(String nodeId) {
        return switch (phase) {
            case STABLE, SYNCING -> inOldConfig(nodeId);
            case OLD_NEW -> inOldConfig(nodeId) || inNewConfig(nodeId);
            case NEW -> inNewConfig(nodeId);
        };
    }

    public boolean hasVotingMajority(int oldVotes, int newVotes) {
        boolean oldMajority = oldVotes > getOldConfigSize() / 2;
        boolean newMajority = newVotes > getNewConfigSize() / 2;
        return switch (phase) {
            case STABLE, SYNCING -> oldMajority;
            case OLD_NEW -> oldMajority && newMajority;
            case NEW -> newMajority;
        };
    }

    public void exchangeConfig() {
        endpointMap.clear();
        endpointMap.putAll(newConfigMap);
        newConfigMap.clear();
    }

    public boolean syncingCompleted() {
        for (Entry<String, Endpoint> entry : newConfigMap.entrySet()) {
            if (!selfId.equals(entry.getKey()) && find(entry.getKey()).getMatchIndex() < logSynCompleteState) {
                log.info("log syn is uncompleted, node is {}, logSynCompleteState is {}.", entry, logSynCompleteState);
                return false;
            }
        }
        return true;
    }

    public List<Endpoint> getAllEndpointExceptSelf() {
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

    public List<EndpointMetaData> getAllEndpointMetaData() {
        List<EndpointMetaData> result = new ArrayList<>();
        endpointMap.forEach((id, endpoint) -> result.add(endpoint.getMetaData()));
        return result;
    }

    public int getNewCommitIndexFromNewConfig() {
        return getNewCommitIndexFrom(newConfigMap);
    }

    public int getNewCommitIndexFromOldConfig() {
        return getNewCommitIndexFrom(endpointMap);
    }

    public int getNewCommitIndexFrom(Map<String, Endpoint> endpointMap) {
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
    public void replaceOldConfig(Set<EndpointMetaData> metaData) {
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

    public byte[] getOldNewConfigBytes() {
        Set<EndpointMetaData> oldConfigs = new HashSet<>(endpointMap.size());
        endpointMap.forEach((id, endpoint) -> oldConfigs.add(endpoint.getMetaData()));
        Set<EndpointMetaData> newConfigs = new HashSet<>(newConfigMap.size());
        newConfigMap.forEach((id, endpoint) -> newConfigs.add(endpoint.getMetaData()));
        OldNewConfig oldNewConfig = new OldNewConfig(oldConfigs, newConfigs);
        return oldNewConfigFactory.serialize(oldNewConfig);
    }

    public byte[] getStableConfigBytes() {
        return newConfigFactory.serialize(new NewConfig(getAllEndpointMetaData()));
    }

    public byte[] getNewConfigBytes() {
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
