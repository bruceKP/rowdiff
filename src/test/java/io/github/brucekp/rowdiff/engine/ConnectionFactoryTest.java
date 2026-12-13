package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.DriverManagerConnectionFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 连接工厂的 toString 不能带出明文密码：这个对象以后可能被打印进日志。 */
class ConnectionFactoryTest {

    private static final String PASSWORD = "s3cret-pa55";

    @Test
    void toStringHidesThePassword() {
        DriverManagerConnectionFactory factory = new DriverManagerConnectionFactory(
                "jdbc:mysql://localhost:3306/demo", "root", PASSWORD, "com.mysql.cj.jdbc.Driver");

        String text = factory.toString();

        assertFalse(text.contains(PASSWORD), text);
        // 其余字段照常显示，排查连接问题时用得上
        assertTrue(text.contains("jdbc:mysql://localhost:3306/demo"), text);
        assertTrue(text.contains("root"), text);
        assertTrue(text.contains("com.mysql.cj.jdbc.Driver"), text);
    }
}
