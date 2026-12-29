package org.securechat.mobile.core.syncnet;

import java.io.IOException;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * 多副本拉取协调器：从来源游标开始逐页拉取、校验、合并，并在每一页成功后
 * 持久化该来源的游标。
 *
 * <p>语义保证：</p>
 * <ul>
 *   <li>起始游标从 {@link SyncCursorStore} 按 (sourceId, groupId) 读取，缺失时用
 *       {@link SyncCursor#initial(String)}；游标群归属不符会在发起网络请求前失败；</li>
 *   <li>每个非空页先完整校验（EventValidator）再 merge，最后才 put 游标；校验失败、
 *       merge 抛异常或网络/协议失败都不会写入该失败页的游标；已成功的页保持已提交；</li>
 *   <li>空页没有可合并内容，不触发 merge，也不改变/重写游标；遇到空页或达到
 *       maxPages 即停止；再次调用可从持久化游标续传；</li>
 *   <li>merge 必须幂等（ReplicaEventStore 契约），所以崩溃后重拉上一页只会产生
 *       duplicate，不会重复插入或丢事件。</li>
 * </ul>
 *
 * <p>默认校验器只做结构校验，不验证签名；生产必须注入基于可信成员公钥的
 * {@link EventValidator}（例如 {@link Ed25519EventValidator}）。本类不是线程安全的，
 * 同一来源的并发拉取应由调用方串行化。</p>
 */
public final class ReplicaSyncCoordinator {
    /** 单次 pullFrom 的最大页数，与 ReplicaSyncClient 的分页硬上限一致。 */
    public static final int MAX_PAGES = ReplicaSyncClient.MAX_PAGES_PER_PULL;

    private final ReplicaEventStore store;
    private final SyncCursorStore cursorStore;
    private final String sourceId;
    private final EventValidator validator;

    public ReplicaSyncCoordinator(ReplicaEventStore store, SyncCursorStore cursorStore,
                                  String sourceId) {
        this(store, cursorStore, sourceId, new StructuralEventValidator());
    }

    public ReplicaSyncCoordinator(ReplicaEventStore store, SyncCursorStore cursorStore,
                                  String sourceId, EventValidator validator) {
        if (store == null) throw new IllegalArgumentException("store");
        if (cursorStore == null) throw new IllegalArgumentException("cursorStore");
        requireText(sourceId, "sourceId");
        if (validator == null) throw new IllegalArgumentException("validator");
        this.store = store;
        this.cursorStore = cursorStore;
        this.sourceId = sourceId;
        this.validator = validator;
    }

    /**
     * 从持久化的来源游标开始拉取 groupId 的事件，最多 maxPages 页，每页最多 pageSize 条。
     *
     * @throws IOException 网络/协议失败或客户端返回非 OK 状态
     * @throws EventValidationException 页内事件未通过 validator
     * @throws IllegalArgumentException 本地参数非法或存储游标属于其他群
     * @throws IllegalStateException 客户端返回了不一致的分页游标或 store 返回 null
     */
    public PullSummary pullFrom(ReplicaSyncClient client, String groupId, int pageSize,
                                int maxPages) throws IOException {
        if (client == null) throw new IllegalArgumentException("client");
        requireText(groupId, "groupId");
        if (pageSize < 1 || pageSize > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("pageSize must be 1.."
                    + SyncEvents.MAX_PAGE_SIZE);
        }
        if (maxPages < 1 || maxPages > MAX_PAGES) {
            throw new IllegalArgumentException("maxPages must be 1.." + MAX_PAGES);
        }

        SyncCursor current = cursorStore.get(sourceId, groupId);
        if (current == null) current = SyncCursor.initial(groupId);
        if (!groupId.equals(current.groupId)) {
            throw new IllegalArgumentException("stored cursor belongs to another group");
        }

        int pages = 0;
        int fetched = 0;
        int added = 0;
        int duplicate = 0;
        int conflict = 0;
        int invalid = 0;
        boolean reachedEnd = false;

        while (pages < maxPages) {
            ReplicaSyncClient.PullResult page = client.pullOnce(groupId, current, pageSize);
            pages++;
            if (page == null) {
                throw new IllegalStateException("client returned null page");
            }
            if (!groupId.equals(page.groupId)) {
                throw new IllegalStateException("client returned page for another group");
            }
            if (page.events == null) {
                throw new IllegalStateException("client returned null event list");
            }
            if (page.cursor == null || !groupId.equals(page.cursor.groupId)) {
                throw new IllegalStateException("client returned invalid page cursor");
            }
            if (page.events.size() > pageSize) {
                throw new IllegalStateException("client returned oversized page");
            }

            // 校验整页通过之前不触碰本地存储和来源游标。
            for (Event event : page.events) {
                validator.validate(groupId, event);
            }

            SyncCursor expected = SyncCursor.advance(current, page.events);
            if (!expected.equals(page.cursor)) {
                throw new IllegalStateException("client page cursor does not match page events");
            }

            if (page.events.isEmpty()) {
                // 空页没有可合并内容，游标也不会变化；不必触发一次写事务。
                reachedEnd = true;
                break;
            }

            MergeResult merged = store.merge(sourceId, groupId, page.events,
                    System.currentTimeMillis());
            if (merged == null) {
                throw new IllegalStateException("event store returned null merge result");
            }
            if (merged.invalid > 0) {
                throw new IllegalStateException(
                        "event store rejected " + merged.invalid + " event(s) in validated page");
            }
            added += merged.added;
            duplicate += merged.duplicate;
            conflict += merged.conflict;
            invalid += merged.invalid;
            fetched += page.events.size();

            // merge 成功后才持久化该页游标；空页不改变游标时不重复写。
            if (!page.cursor.equals(current)) {
                cursorStore.put(sourceId, groupId, page.cursor, System.currentTimeMillis());
            }
            current = page.cursor;
        }

        return new PullSummary(sourceId, groupId, pages, fetched, added, duplicate,
                conflict, invalid, current, reachedEnd);
    }

    /** 一次 pullFrom 的结果统计与结束游标。 */
    public static final class PullSummary {
        public final String sourceId;
        public final String groupId;
        public final int pages;
        public final int fetched;
        public final int added;
        public final int duplicate;
        public final int conflict;
        public final int invalid;
        public final SyncCursor cursor;
        public final boolean reachedEnd;

        private PullSummary(String sourceId, String groupId, int pages, int fetched,
                            int added, int duplicate, int conflict, int invalid,
                            SyncCursor cursor, boolean reachedEnd) {
            this.sourceId = sourceId;
            this.groupId = groupId;
            this.pages = pages;
            this.fetched = fetched;
            this.added = added;
            this.duplicate = duplicate;
            this.conflict = conflict;
            this.invalid = invalid;
            this.cursor = cursor;
            this.reachedEnd = reachedEnd;
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
