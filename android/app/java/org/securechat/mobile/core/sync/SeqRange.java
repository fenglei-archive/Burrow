package org.securechat.mobile.core.sync;

/**
 * 闭区间的缺失作者序号段 [from, to]，不展开成单个 Long 列表。
 * 即使缺口很大（例如 1..1_999_999_999）也只占一个对象。
 */
public final class SeqRange {
    public final long from;
    public final long to;

    public SeqRange(long from, long to) {
        if (from < 1L) throw new IllegalArgumentException("from must be >= 1");
        if (to < from) throw new IllegalArgumentException("to must be >= from");
        this.from = from;
        this.to = to;
    }

    public long count() {
        return to - from + 1L;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SeqRange)) return false;
        SeqRange that = (SeqRange) o;
        return from == that.from && to == that.to;
    }

    @Override
    public int hashCode() {
        int h = (int) (from ^ (from >>> 32));
        h = 31 * h + (int) (to ^ (to >>> 32));
        return h;
    }

    @Override
    public String toString() {
        return "[" + from + "," + to + "]";
    }
}
