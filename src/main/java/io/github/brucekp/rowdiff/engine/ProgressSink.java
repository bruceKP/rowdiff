package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.TableResult;

import java.util.function.Consumer;

/**
 * 进度回调：开始 / 行数已知 / 每完成一个块 / 本表结束（含结果）。比对引擎只负责调用回调，控制台渲染由实现方
 * （{@link ConsoleProgressSink}）负责。
 * 进度回调只用于展示：所有回调都经 {@link #emit} 发出，回调抛出的运行时异常不会改变比对结果，也不会中止整次运行。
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

    /**
     * 调用一个进度回调：回调抛出的运行时异常在这里吞掉。
     * 回调的故障不属于比对结果——不吞掉的话，结束回调的异常会让表被错标成失败，整次运行也会中止。
     * 调用方每次比对只在返回结果前（正常）或失败时各调用一次结束回调，这里不做去重。
     */
    static void emit(ProgressSink sink, Consumer<ProgressSink> event) {
        try {
            event.accept(sink);
        } catch (RuntimeException ignored) {
            // 回调只用于展示
        }
    }

    static ProgressSink noop() {
        return new ProgressSink() {
            @Override public void began(String t) {}
            @Override public void chunkDone(String t, long n) {}
            @Override public void finished(String t, TableResult r) {}
        };
    }
}