package io.github.brucekp.rowdiff.demo;

import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.Support.DriverManagerConnectionFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Random;

/** 造数 + 差异注入。同一种子两端跑出同一批行；diffRate&gt;0 时按概率篡改非主键列。 */
public final class DemoDataGenerator {

    /** 篡改金额的固定偏移：pad=0 时也必须产生可见差异。 */
    private static final BigDecimal MUTATE_AMOUNT_DELTA = new BigDecimal("0.01");
    /** 篡改时间戳的固定偏移（毫秒）：pad=0 时也必须产生可见差异。 */
    private static final long MUTATE_MILLIS = 1000L;

    private DemoDataGenerator() {}

    /** 测试便捷入口：从连接元数据推方言，固定 seed=42、pad=0。 */
    public static void seed(Connection conn, String table, long rows, double diffRate) throws Exception {
        seed(conn, Dialects.of(conn.getMetaData().getURL()), table, 0, 42, rows, diffRate);
    }

    public static void main(String[] args) throws Exception {
        String url = arg(args, "--url", null);
        String user = arg(args, "--user", "root");
        String pass = arg(args, "--pass", "rowdiff");
        long rows = Long.parseLong(arg(args, "--rows", "10000"));
        double rate = Double.parseDouble(arg(args, "--diff-rate", "0"));
        try (Connection conn = open(url, user, pass)) {
            Dialect dialect = Dialects.of(url);
            seed(conn, dialect, tableArg(args), 10, 42, rows, rate);
        }
    }

    /** 命令行的 --table：选表名，不给时是 orders（基准用它区分多张同结构的表）。 */
    static String tableArg(String[] args) {
        return arg(args, "--table", "orders");
    }

    /**
     * 打开造数用的连接。与比对入口用同一个连接工厂：驱动类不在 classpath 里时，得到的是同一句带 -cp 写法的提示。
     */
    static Connection open(String url, String user, String pass) throws Exception {
        String jdbcUrl = url.contains("?") ? url
                : url + "?useServerPrepStmts=false&rewriteBatchedStatements=true";
        return new DriverManagerConnectionFactory(jdbcUrl, user, pass, Dialects.of(url)).open();
    }

    private static String arg(String[] args, String key, String def) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) return args[i + 1];
        }
        return def;
    }

    /** 真正实现：建表（方言 quoting）、DROP IF EXISTS、按 5000/批插行、按 diffRate 篡改非主键列。 */
    public static void seed(Connection conn, Dialect dialect, String table,
                            int pad, long seed, long rows, double diffRate) throws Exception {
        String q = dialect.quote(table);
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + q);
            st.execute("CREATE TABLE " + q + " ("
                    + dialect.quote("id") + " BIGINT PRIMARY KEY,"
                    + dialect.quote("customer") + " VARCHAR(100),"
                    + dialect.quote("amount") + " DECIMAL(12,2),"
                    + dialect.quote("status") + " VARCHAR(20),"
                    + dialect.quote("created_at") + " TIMESTAMP)");
        }
        Random rnd = new Random(seed);
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + q
                + " VALUES (?,?,?,?,?)")) {
            for (long id = 1; id <= rows; id++) {
                boolean mutate = rnd.nextDouble() < diffRate;
                // 无条件抽满四个基值：mutate 只覆盖结果、不改变抽取次数，
                // 否则篡改行会跳过随机抽取，下游随机流与对端错位、差异行数级联放大
                String customer = "customer-" + rnd.nextInt(1000);
                BigDecimal amount = BigDecimal.valueOf(rnd.nextInt(1_000_000), 2);
                String status = rnd.nextBoolean() ? "ACTIVE" : "INACTIVE";
                long createdAt = 1_760_000_000_000L + rnd.nextInt(31_536_000) * 1000L;
                if (mutate) {
                    customer = "mutated-" + pad;
                    amount = amount.add(MUTATE_AMOUNT_DELTA);
                    status = "corrupted" + pad;
                    createdAt += MUTATE_MILLIS + pad;
                }
                ps.setLong(1, id);
                ps.setString(2, customer);
                ps.setBigDecimal(3, amount);
                ps.setString(4, status);
                ps.setTimestamp(5, new java.sql.Timestamp(createdAt));
                ps.addBatch();
                if (id % 5000 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }
}