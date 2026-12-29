package org.securechat.mobile.core.sync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;

/**
 * 作者序号缺口检测。
 *
 * <p>实现不遍历 1..maxAuthorSeq，而是对已见序号排序后按相邻差值生成缺失区间，
 * 因此最高序号很大时也不会随序号值循环。每个作者的缺失区间列表还有上限，
 * 超过时只标记 truncated，不影响 missingCount / needsBackfill 的准确性。</p>
 */
public final class SyncGaps {
    public static final int DEFAULT_MAX_RANGES = 64;
    /** 单作者单次报告的缺失区间硬上限。 */
    public static final int MAX_RANGES_LIMIT = 1024;

    private SyncGaps() {}

    /**
     * 找出一个群内所有存在缺口的作者，使用默认区间上限 {@link #DEFAULT_MAX_RANGES}。
     */
    public static List<SyncGap> inGroup(EventLog log, String groupId) {
        return inGroup(log, groupId, DEFAULT_MAX_RANGES);
    }

    /**
     * 找出一个群内所有存在缺口的作者，按 authorId 字典序返回。
     * 没有缺口的作者不出现在结果中。
     */
    public static List<SyncGap> inGroup(EventLog log, String groupId,
                                        int maxRangesPerAuthor) {
        requireLogAndGroup(log, groupId);
        requireRangeLimit(maxRangesPerAuthor);
        Map<String, TreeSet<Long>> seqsByAuthor = new TreeMap<>();
        for (Event e : log.ordered()) {
            if (!groupId.equals(e.groupId)) continue;
            TreeSet<Long> seqs = seqsByAuthor.get(e.authorId);
            if (seqs == null) {
                seqs = new TreeSet<>();
                seqsByAuthor.put(e.authorId, seqs);
            }
            seqs.add(e.authorSeq);
        }
        List<SyncGap> gaps = new ArrayList<>();
        for (Map.Entry<String, TreeSet<Long>> entry : seqsByAuthor.entrySet()) {
            SyncGap gap = buildGap(groupId, entry.getKey(), entry.getValue(),
                    maxRangesPerAuthor);
            if (gap.needsBackfill()) gaps.add(gap);
        }
        return Collections.unmodifiableList(gaps);
    }

    /**
     * 检测单个作者的缺口，使用默认区间上限 {@link #DEFAULT_MAX_RANGES}。
     */
    public static SyncGap forAuthor(EventLog log, String groupId, String authorId) {
        return forAuthor(log, groupId, authorId, DEFAULT_MAX_RANGES);
    }

    /**
     * 检测单个作者的缺口；没有事件或没有缺口时返回空缺口报告。
     */
    public static SyncGap forAuthor(EventLog log, String groupId, String authorId,
                                    int maxRangesPerAuthor) {
        requireLogAndGroup(log, groupId);
        requireText(authorId, "authorId");
        requireRangeLimit(maxRangesPerAuthor);
        TreeSet<Long> seqs = new TreeSet<>();
        for (Event e : log.ordered()) {
            if (groupId.equals(e.groupId) && authorId.equals(e.authorId)) {
                seqs.add(e.authorSeq);
            }
        }
        return buildGap(groupId, authorId, seqs, maxRangesPerAuthor);
    }

    private static SyncGap buildGap(String groupId, String authorId, TreeSet<Long> seqs,
                                    int maxRangesPerAuthor) {
        if (seqs.isEmpty()) {
            return new SyncGap(groupId, authorId, 0L, 0L,
                    Collections.<SeqRange>emptyList(), false);
        }
        long max = seqs.last();
        long missingCount = max - (long) seqs.size();
        List<SeqRange> ranges = new ArrayList<>();
        boolean truncated = false;
        long previous = 0L;
        for (Long boxed : seqs) {
            long seq = boxed;
            if (seq > previous + 1L) {
                if (ranges.size() < maxRangesPerAuthor) {
                    ranges.add(new SeqRange(previous + 1L, seq - 1L));
                } else {
                    truncated = true;
                }
            }
            previous = seq;
        }
        return new SyncGap(groupId, authorId, max, missingCount, ranges, truncated);
    }

    private static void requireLogAndGroup(EventLog log, String groupId) {
        if (log == null) throw new IllegalArgumentException("log");
        requireText(groupId, "groupId");
    }

    private static void requireRangeLimit(int maxRangesPerAuthor) {
        if (maxRangesPerAuthor < 1 || maxRangesPerAuthor > MAX_RANGES_LIMIT) {
            throw new IllegalArgumentException("maxRangesPerAuthor must be 1.."
                    + MAX_RANGES_LIMIT);
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
