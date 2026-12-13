package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.TableResult;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 控制台进度（spec §6.4）：每张表开始、块进度（每 10 块一行）、结束时各打一行。
 * 多张表并行时共用一个实例：每一行先拼成完整的一行，再在锁内一次性写出，行与行之间不会交错。
 */
public final class ConsoleProgressSink implements ProgressSink {

    /** 每完成这么多块打一行进度。 */
    static final int PROGRESS_EVERY = 10;

    /** 请求比对的表，按请求顺序排列，用来给每张表标 [i/n]。 */
    private final List<String> tables;
    private final PrintStream out;
    private final Map<String, Long> estimatedChunks = new ConcurrentHashMap<>();

    public ConsoleProgressSink(List<String> tables) {
        this(tables, System.out);
    }

    ConsoleProgressSink(List<String> tables, PrintStream out) {
        this.tables = List.copyOf(tables);
        this.out = out;
    }

    @Override
    public void began(String table) {
        println(label(table) + " 开始比对");
    }

    @Override
    public void planned(String table, long estimatedChunks) {
        this.estimatedChunks.put(table, estimatedChunks);
    }

    @Override
    public void chunkDone(String table, long chunksDone) {
        if (chunksDone % PROGRESS_EVERY != 0) {
            return;
        }
        long estimated = estimatedChunks.getOrDefault(table, 0L);
        // 源端取完后目标端还有剩余行时，已完成的块会比估算多 1；估算为 0（空表）时同样按已完成显示。百分比封顶在 100%
        int percent = estimated <= 0 || chunksDone >= estimated ? 100 : (int) (chunksDone * 100 / estimated);
        println(label(table) + " 已比对 " + chunksDone + "/" + estimated + " 块（" + percent + "%）");
    }

    @Override
    public void finished(String table, TableResult result) {
        println(label(table) + "：" + result.summary());
    }

    /** 表在请求顺序里的序号 [i/n]；不在清单里的表不带序号。 */
    private String label(String table) {
        int index = tables.indexOf(table);
        return (index < 0 ? "" : "[" + (index + 1) + "/" + tables.size() + "] ") + "表 " + table;
    }

    private void println(String line) {
        synchronized (out) {
            out.println(line);
        }
    }
}
