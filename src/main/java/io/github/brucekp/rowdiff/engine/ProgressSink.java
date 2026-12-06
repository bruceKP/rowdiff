package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.TableResult;

/** 进度回调：开始 / 每完成一个块 / 本表结束（含结果）。T8 编排层接控制台渲染。 */
public interface ProgressSink {

    void began(String table);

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