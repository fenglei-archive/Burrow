package org.securechat.mobile.core.sync;

/**
 * 一次远端事件合并的分类计数。
 *
 * <ul>
 *   <li>added：按本机 EventLog 语义成功追加；</li>
 *   <li>duplicate：事件 id 已存在（包括批内重复），未改变日志；</li>
 *   <li>conflict：事件 id 未见过，但 (groupId, authorId, authorSeq) 已被占用，
 *       EventLog 保持原事件并把新事件记入 conflicts；</li>
 *   <li>invalid：输入集合中的 null 条目。</li>
 * </ul>
 */
public final class MergeResult {
    public final int added;
    public final int duplicate;
    public final int conflict;
    public final int invalid;

    public MergeResult(int added, int duplicate, int conflict, int invalid) {
        this.added = added;
        this.duplicate = duplicate;
        this.conflict = conflict;
        this.invalid = invalid;
    }

    public long total() {
        return (long) added + duplicate + conflict + invalid;
    }

    public boolean changed() {
        return added > 0;
    }

    @Override
    public String toString() {
        return "MergeResult{added=" + added + ", duplicate=" + duplicate
                + ", conflict=" + conflict + ", invalid=" + invalid + "}";
    }
}
