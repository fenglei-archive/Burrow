package org.securechat.mobile.core.transport;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存端点目录：按设备/身份（owner）维护多个传输端点，所有公开方法线程安全。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>同一 owner 下，{@code (transportId, address, port)} 唯一；重复添加会以新记录
 *       刷新优先级、有效期和签名，不会产生第二条。</li>
 *   <li>选择时先排除已过期端点（{@code now >= expiresAt}，{@code expiresAt == 0} 永不过期），
 *       再按优先级从高到低排序；优先级相同时，有效期更晚者优先
 *       （永不过期视为最晚），最后按 transportId、address、port 升序保证确定性。</li>
 *   <li>选择与 fallback 查询不会修改目录；清理过期记录需要显式调用 pruneExpired。</li>
 *   <li>返回的列表是快照且不可修改；Endpoint 本身不可变，可安全跨线程使用。</li>
 * </ul>
 *
 * <p>这是进程内目录，不负责持久化或端点签名校验。</p>
 */
public final class EndpointBook {
    /** 优先级高在前；同优先级时有效期晚在前（0=永不过期视为无限晚）。 */
    public static final Comparator<Endpoint> PREFERRED_FIRST = new Comparator<Endpoint>() {
        @Override
        public int compare(Endpoint a, Endpoint b) {
            int c = Integer.compare(b.priority, a.priority);
            if (c != 0) return c;
            c = Long.compare(effectiveExpiry(b), effectiveExpiry(a));
            if (c != 0) return c;
            c = a.transportId.compareTo(b.transportId);
            if (c != 0) return c;
            c = a.address.compareTo(b.address);
            if (c != 0) return c;
            return Integer.compare(a.port, b.port);
        }

        private long effectiveExpiry(Endpoint endpoint) {
            return endpoint.expiresAt == 0L ? Long.MAX_VALUE : endpoint.expiresAt;
        }
    };

    private final Map<String, Map<EndpointKey, Endpoint>> byOwner =
            new LinkedHashMap<>();

    /**
     * 添加或刷新端点。
     *
     * @return 该位置此前不存在时返回 true；已存在并刷新元数据时返回 false
     */
    public synchronized boolean add(String ownerId, Endpoint endpoint) {
        String owner = requireOwner(ownerId);
        if (endpoint == null) {
            throw new IllegalArgumentException("endpoint is required");
        }
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        if (endpoints == null) {
            endpoints = new LinkedHashMap<>();
            byOwner.put(owner, endpoints);
        }
        Endpoint previous = endpoints.put(new EndpointKey(endpoint), endpoint);
        return previous == null;
    }

    /**
     * 批量添加或刷新端点，返回新增的位置数量；重复位置只刷新元数据。
     */
    public synchronized int addAll(String ownerId, Collection<Endpoint> endpoints) {
        String owner = requireOwner(ownerId);
        if (endpoints == null) return 0;
        int added = 0;
        for (Endpoint endpoint : endpoints) {
            if (endpoint == null) {
                throw new IllegalArgumentException("endpoint is required");
            }
            if (add(owner, endpoint)) added++;
        }
        return added;
    }

    /** 按位置删除端点；端点对象上的优先级/有效期变化不影响匹配。 */
    public synchronized boolean remove(String ownerId, Endpoint endpoint) {
        String owner = requireOwner(ownerId);
        if (endpoint == null) return false;
        return removeKey(owner, new EndpointKey(endpoint));
    }

    /** 按位置字段删除端点。 */
    public synchronized boolean remove(String ownerId, String transportId,
                                      String address, int port) {
        String owner = requireOwner(ownerId);
        EndpointKey key = new EndpointKey(
                Endpoint.requireTransportId(transportId),
                Endpoint.requireAddress(address),
                Endpoint.requirePort(port));
        return removeKey(owner, key);
    }

    /** 删除某 owner 下的全部端点，返回删除数量。 */
    public synchronized int clear(String ownerId) {
        String owner = requireOwner(ownerId);
        Map<EndpointKey, Endpoint> removed = byOwner.remove(owner);
        return removed == null ? 0 : removed.size();
    }

    /** 清空整个目录，返回删除数量。 */
    public synchronized int clear() {
        int removed = size();
        byOwner.clear();
        return removed;
    }

    /** 按位置判断端点是否存在。 */
    public synchronized boolean contains(String ownerId, Endpoint endpoint) {
        String owner = requireOwner(ownerId);
        if (endpoint == null) return false;
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        return endpoints != null && endpoints.containsKey(new EndpointKey(endpoint));
    }

    /** 某 owner 下的端点数量，包含已过期但尚未清理的记录。 */
    public synchronized int size(String ownerId) {
        String owner = requireOwner(ownerId);
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        return endpoints == null ? 0 : endpoints.size();
    }

    /** 整个目录的端点数量，包含已过期但尚未清理的记录。 */
    public synchronized int size() {
        int total = 0;
        for (Map<EndpointKey, Endpoint> endpoints : byOwner.values()) {
            total += endpoints.size();
        }
        return total;
    }

    /** 选择任意传输中当前最优的有效端点；没有时返回 null。 */
    public synchronized Endpoint select(String ownerId, long now) {
        List<Endpoint> ordered = ranked(ownerId, null, null, now);
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    /** 仅在指定 transportId 的有效端点中选择最优者；没有时返回 null。 */
    public synchronized Endpoint selectForTransport(String ownerId, String transportId, long now) {
        List<Endpoint> ordered = ranked(ownerId,
                Endpoint.requireTransportId(transportId), null, now);
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    /**
     * 返回某 owner 当前全部有效端点，按首选到备选排序。
     * 列表第一个即 select 的结果；后续元素依次为 fallback。
     */
    public synchronized List<Endpoint> fallbackOrder(String ownerId, long now) {
        return ranked(ownerId, null, null, now);
    }

    /**
     * 首选端点失败后的 fallback 顺序：返回全部有效端点，但排除与 failed
     * 位置相同的端点（即使 failed 的优先级或有效期已变化）。failed 不在目录中也会被排除。
     */
    public synchronized List<Endpoint> fallbackOrder(String ownerId, Endpoint failed, long now) {
        return ranked(ownerId, null, failed, now);
    }

    /** 仅限指定 transportId 的有效端点，按首选到备选排序。 */
    public synchronized List<Endpoint> fallbackForTransport(String ownerId,
                                                            String transportId, long now) {
        return ranked(ownerId, Endpoint.requireTransportId(transportId), null, now);
    }

    /** 指定 transportId 下，排除 failed 位置后的 fallback 顺序。 */
    public synchronized List<Endpoint> fallbackForTransport(String ownerId, String transportId,
                                                            Endpoint failed, long now) {
        return ranked(ownerId, Endpoint.requireTransportId(transportId), failed, now);
    }

    /** 清理某 owner 下所有已过期端点，返回删除数量。 */
    public synchronized int pruneExpired(String ownerId, long now) {
        String owner = requireOwner(ownerId);
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        if (endpoints == null) return 0;
        int removed = 0;
        Iterator<Map.Entry<EndpointKey, Endpoint>> iterator =
                endpoints.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().isExpired(now)) {
                iterator.remove();
                removed++;
            }
        }
        if (endpoints.isEmpty()) byOwner.remove(owner);
        return removed;
    }

    /** 清理整个目录中所有已过期端点，返回删除数量。 */
    public synchronized int pruneExpired(long now) {
        int removed = 0;
        Iterator<Map.Entry<String, Map<EndpointKey, Endpoint>>> owners =
                byOwner.entrySet().iterator();
        while (owners.hasNext()) {
            Map<EndpointKey, Endpoint> endpoints = owners.next().getValue();
            Iterator<Map.Entry<EndpointKey, Endpoint>> iterator =
                    endpoints.entrySet().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().getValue().isExpired(now)) {
                    iterator.remove();
                    removed++;
                }
            }
            if (endpoints.isEmpty()) owners.remove();
        }
        return removed;
    }

    private List<Endpoint> ranked(String ownerId, String transportFilter,
                                  Endpoint failed, long now) {
        String owner = requireOwner(ownerId);
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        if (endpoints == null) return Collections.emptyList();
        EndpointKey failedKey = failed == null ? null : new EndpointKey(failed);
        List<Endpoint> out = new ArrayList<>(endpoints.size());
        for (Endpoint endpoint : endpoints.values()) {
            if (transportFilter != null
                    && !transportFilter.equals(endpoint.transportId)) {
                continue;
            }
            if (endpoint.isExpired(now)) continue;
            if (failedKey != null && failedKey.matches(endpoint)) continue;
            out.add(endpoint);
        }
        Collections.sort(out, PREFERRED_FIRST);
        return Collections.unmodifiableList(out);
    }

    private boolean removeKey(String owner, EndpointKey key) {
        Map<EndpointKey, Endpoint> endpoints = byOwner.get(owner);
        if (endpoints == null) return false;
        boolean removed = endpoints.remove(key) != null;
        if (endpoints.isEmpty()) byOwner.remove(owner);
        return removed;
    }

    private static String requireOwner(String ownerId) {
        if (ownerId == null) {
            throw new IllegalArgumentException("ownerId is required");
        }
        String normalized = ownerId.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("ownerId is required");
        }
        return normalized;
    }

    /** 端点去重键，只用位置字段。 */
    private static final class EndpointKey {
        private final String transportId;
        private final String address;
        private final int port;

        private EndpointKey(Endpoint endpoint) {
            this(endpoint.transportId, endpoint.address, endpoint.port);
        }

        private EndpointKey(String transportId, String address, int port) {
            this.transportId = transportId;
            this.address = address;
            this.port = port;
        }

        private boolean matches(Endpoint endpoint) {
            return port == endpoint.port
                    && transportId.equals(endpoint.transportId)
                    && address.equals(endpoint.address);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof EndpointKey)) return false;
            EndpointKey that = (EndpointKey) other;
            return port == that.port
                    && transportId.equals(that.transportId)
                    && address.equals(that.address);
        }

        @Override
        public int hashCode() {
            int result = transportId.hashCode();
            result = 31 * result + address.hashCode();
            result = 31 * result + port;
            return result;
        }
    }
}
