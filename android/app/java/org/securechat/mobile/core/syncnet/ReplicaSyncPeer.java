package org.securechat.mobile.core.syncnet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.transport.Endpoint;

/**
 * 一个可拉取的远端副本：来源身份、所属群和候选传输端点。
 *
 * <p>{@code sourceId} 同时用作 {@link ReplicaSyncCoordinator} 的来源游标键和
 * {@link ReplicaEventStore#merge} 的来源标识；{@code groupId} 是本次拉取的群。
 * 同一远端可以在不同群中各有一个 peer，各自的游标互不影响。</p>
 *
 * <p>{@code endpoints} 在构造时复制并做成不可修改列表；其中可能有重复位置、
 * 已过期或顺序混乱的记录，排序、过期过滤和去重在真正拉取时由
 * {@link TransportSyncRuntime} 统一处理。端点本身不可变，可安全跨线程共享。</p>
 */
public final class ReplicaSyncPeer {
    public final String sourceId;
    public final String groupId;
    public final List<Endpoint> endpoints;

    /**
     * @param sourceId  远端副本来源 id，非空
     * @param groupId   群 id，非空
     * @param endpoints 非空的候选端点列表，元素非 null
     */
    public ReplicaSyncPeer(String sourceId, String groupId, List<Endpoint> endpoints) {
        requireText(sourceId, "sourceId");
        requireText(groupId, "groupId");
        if (endpoints == null) {
            throw new IllegalArgumentException("endpoints is required");
        }
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("endpoints must contain at least one endpoint");
        }
        List<Endpoint> copy = new ArrayList<>(endpoints.size());
        for (Endpoint endpoint : endpoints) {
            if (endpoint == null) {
                throw new IllegalArgumentException("endpoint is required");
            }
            copy.add(endpoint);
        }
        this.sourceId = sourceId;
        this.groupId = groupId;
        this.endpoints = Collections.unmodifiableList(copy);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
