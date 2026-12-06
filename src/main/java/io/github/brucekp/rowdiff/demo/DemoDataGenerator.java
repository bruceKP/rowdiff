package io.github.brucekp.rowdiff.demo;

import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Random;

/** 造数 + 差异注入。同一种子两端跑出同一批行；diffRate&gt;0 时按概率篡改非主键列。 */
public final class DemoDataGenerator {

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
            seed(conn, dialect, "orders", 10, 42, rows, rate);
        }
    }

    static Connection open(String url, String user, String pass) throws Exception {
        Class.forName(Dialects.of(url).driverClass());
        String jdbcUrl = url.contains("?") ? url
                : url + "?useServerPrepStmts=false&rewriteBatchedStatements=true";
        return DriverManager.getConnection(jdbcUrl, user, pass);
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
                ps.setLong(1, id);
                ps.setString(2, customer(rnd, mutate, pad));
                ps.setBigDecimal(3, amount(rnd, mutate, pad));
                ps.setString(4, status(rnd, mutate, pad));
                ps.setTimestamp(5, timestamp(rnd, mutate, pad));
                ps.addBatch();
                if (id % 5000 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }

    private static String customer(Random r, boolean mutate, int pad) {
        return mutate ? "mutated-" + pad : "customer-" + r.nextInt(1000);
    }

    private static BigDecimal amount(Random r, boolean mutate, int pad) {
        BigDecimal v = BigDecimal.valueOf(r.nextInt(1_000_000), 2);
        return mutate ? v.add(BigDecimal.valueOf(pad)) : v;
    }

    private static String status(Random r, boolean mutate, int pad) {
        return mutate ? "corrupted" + pad : (r.nextBoolean() ? "ACTIVE" : "INACTIVE");
    }

    private static java.sql.Timestamp timestamp(Random r, boolean mutate, int pad) {
        long base = 1_760_000_000_000L + r.nextInt(31_536_000) * 1000L;
        return new java.sql.Timestamp(base + (mutate ? pad : 0));
    }
}