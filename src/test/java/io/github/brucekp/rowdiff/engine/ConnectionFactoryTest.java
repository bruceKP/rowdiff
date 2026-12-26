package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.MysqlDialect;
import io.github.brucekp.rowdiff.engine.Support.DriverManagerConnectionFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用 DriverManager 打开连接的工厂：toString 不能带出明文密码（这个对象以后可能被打印进日志），
 * 驱动类不在 classpath 里时要给出能照着做的提示。
 */
class ConnectionFactoryTest {

    private static final String PASSWORD = "s3cret-pa55";

    @Test
    void toStringHidesThePassword() {
        DriverManagerConnectionFactory factory = new DriverManagerConnectionFactory(
                "jdbc:mysql://localhost:3306/demo", "root", PASSWORD, new MysqlDialect());

        String text = factory.toString();

        assertFalse(text.contains(PASSWORD), text);
        // 其余字段照常显示，排查连接问题时用得上
        assertTrue(text.contains("jdbc:mysql://localhost:3306/demo"), text);
        assertTrue(text.contains("root"), text);
        assertTrue(text.contains("com.mysql.cj.jdbc.Driver"), text);
    }

    /** 连接地址里也可能写着密码（password= 参数，或 //用户:密码@主机）：toString 同样不能带出来。 */
    @Test
    void toStringHidesThePasswordInsideTheUrl() {
        DriverManagerConnectionFactory factory = new DriverManagerConnectionFactory(
                "jdbc:mysql://root:url-s3cret@localhost:3306/demo?password=param-s3cret", "root", PASSWORD,
                new MysqlDialect());

        String text = factory.toString();

        assertFalse(text.contains("url-s3cret"), text);
        assertFalse(text.contains("param-s3cret"), text);
        assertTrue(text.contains("url=jdbc:mysql://root:****@localhost:3306/demo?password=****, user=root, pass=****"), text);
    }

    /**
     * 驱动类不在 classpath 里（达梦驱动没有和 rowdiff.jar 一起放进 -cp 时就是这样）：
     * 打开连接时给出一句说明是哪个驱动、怎么带上的提示，原因仍然是 ClassNotFoundException。
     * 用一个测试里才有的方言模拟缺失的驱动类——达梦驱动在测试的类路径上，加载得到。
     */
    @Test
    void missingDriverIsNamedWithAHint() {
        Dialect absent = new MysqlDialect() {
            @Override public String driverClass() { return "no.such.Driver"; }
            @Override public String missingDriverHint() { return "请把驱动的 jar 放进 classpath。"; }
        };
        DriverManagerConnectionFactory factory = new DriverManagerConnectionFactory(
                "jdbc:mysql://localhost:3306/demo", "root", PASSWORD, absent);

        IllegalStateException e = assertThrows(IllegalStateException.class, factory::open);

        assertEquals("JDBC 驱动 no.such.Driver 不在 classpath 里。请把驱动的 jar 放进 classpath。", e.getMessage());
        assertInstanceOf(ClassNotFoundException.class, e.getCause());
    }
}
