package io.github.brucekp.rowdiff.demo;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 造数器命令行参数的自检，不连数据库。 */
class DemoDataGeneratorTest {

    /** --table 选表名；不给时是 orders，给其他参数不影响它。 */
    @Test
    void tableOptionPicksTheTableAndDefaultsToOrders() {
        assertEquals("orders", DemoDataGenerator.tableArg(new String[0]));
        assertEquals("orders", DemoDataGenerator.tableArg(
                new String[]{"--url", "jdbc:mysql://localhost:3307/demo", "--rows", "1000", "--diff-rate", "0.001"}));
        assertEquals("bench_orders2", DemoDataGenerator.tableArg(new String[]{
                "--url", "jdbc:dm://localhost:5236", "--table", "bench_orders2", "--rows", "1000"}));
    }
}
