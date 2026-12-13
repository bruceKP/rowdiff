package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.TableResult;

/**
 * 进度回调：开始 / 行数已知 / 每完成一个块 / 本表结束（含结果）。T8 编排层接控制台渲染。
 * 进度回调只用于展示：TableComparator 保证回调抛出的运行时异常不会改变比对结果。
 */
public interface ProgressSink {

    void began(String table);

    /**
     * 两端行数统计出来后调用一次。estimatedChunks 是按源端行数估算的块数；
     * 源端取完后目标端如果还有剩余行，实际的块数会比它多 1。
     */
    default void planned(String table, long estimatedChunks) {}

    void chunkDone(String table, long chunksDone);

    void finished(String table, TableResult result);

    static ProgressSink noop() {
        return new ProgressSink() {
            @Override public void began(String t) {}
            @Override public void chunkDone(String t, long n) {}
            @Override public void finished(String t, TableResult r) {}
        };
    }
}