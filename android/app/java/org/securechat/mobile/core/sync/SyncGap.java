package org.securechat.mobile.core.sync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 某个 (groupId, authorId) 的作者序号缺口报告。
 *
 * <p>missingCount 是完整的缺失数量；missingRanges 只保留前若干段（由
 * {@link SyncGaps} 的 maxRangesPerAuthor 限制），此时 rangesTruncated 为 true。
 * 即使 missingRanges 被截断，needsBackfill() 仍然准确。</p>
 */
public final class SyncGap {
    public final String groupId;
    public final String authorId;
    public final long maxAuthorSeq;
    public final long missingCount;
    public final List<SeqRange> missingRanges;
    public final boolean rangesTruncated;

    SyncGap(String groupId, String authorId, long maxAuthorSeq, long missingCount,
            List<SeqRange> missingRanges, boolean rangesTruncated) {
        this.groupId = groupId;
        this.authorId = authorId;
        this.maxAuthorSeq = maxAuthorSeq;
        this.missingCount = missingCount;
        this.missingRanges = Collections.unmodifiableList(new ArrayList<>(missingRanges));
        this.rangesTruncated = rangesTruncated;
    }

    public boolean needsBackfill() {
        return missingCount > 0L;
    }

    /** 第一个缺失序号；没有缺口时为 0。 */
    public long firstMissingSeq() {
        return missingRanges.isEmpty() ? 0L : missingRanges.get(0).from;
    }

    @Override
    public String toString() {
        return "SyncGap{group=" + groupId + ", author=" + authorId
                + ", maxSeq=" + maxAuthorSeq + ", missing=" + missingCount
                + ", ranges=" + missingRanges + ", truncated=" + rangesTruncated + "}";
    }
}
