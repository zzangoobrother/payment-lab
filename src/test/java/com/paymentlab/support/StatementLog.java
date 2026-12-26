package com.paymentlab.support;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * 한 스레드가 DB에 보낸 SQL 문장을 기록한다. 이 빈을 {@code @Import}한 컨텍스트의 DataSource를 감싼다.
 * JDBC 배치는 연결 옵션 없이는 문장이 하나씩 나가므로 담은 만큼 센다.
 */
public class StatementLog implements BeanPostProcessor {

    private static final Pattern IN_LIST = Pattern.compile("(?i)\\bin\\s*\\(\\s*(\\?(?:\\s*,\\s*\\?)*)\\s*\\)");

    private final ThreadLocal<List<String>> current = new ThreadLocal<>();

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof DataSource dataSource)) {
            return bean;
        }
        return new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                return wrap(super.getConnection());
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return wrap(super.getConnection(username, password));
            }
        };
    }

    /** 부른 스레드가 work 안에서 보낸 SQL만, 실행한 문장마다 하나씩 준다. */
    public List<String> capture(Runnable work) {
        List<String> sqls = new ArrayList<>();
        current.set(sqls);
        try {
            work.run();
        } finally {
            current.remove();
        }
        return sqls;
    }

    /** 문장들에서 가장 긴 IN 목록의 자리표시자 수. */
    public static int longestInList(List<String> sqls) {
        int longest = 0;
        for (String sql : sqls) {
            Matcher matcher = IN_LIST.matcher(sql);
            while (matcher.find()) {
                longest = Math.max(longest, (int) matcher.group(1).chars().filter(c -> c == '?').count());
            }
        }
        return longest;
    }

    private Connection wrap(Connection connection) {
        return proxy(Connection.class, connection, (method, args, result) -> switch (method.getName()) {
            case "createStatement" -> wrap(Statement.class, (Statement) result, null);
            case "prepareStatement" -> wrap(PreparedStatement.class, (PreparedStatement) result, (String) args[0]);
            case "prepareCall" -> wrap(CallableStatement.class, (CallableStatement) result, (String) args[0]);
            default -> result;
        });
    }

    private <T extends Statement> T wrap(Class<T> type, T statement, String preparedSql) {
        List<String> batch = new ArrayList<>();
        return proxy(type, statement, (method, args, result) -> {
            String name = method.getName();
            if (name.equals("addBatch")) {
                batch.add(args == null ? preparedSql : (String) args[0]);
            } else if (name.equals("clearBatch")) {
                batch.clear();
            } else if (name.equals("executeBatch") || name.equals("executeLargeBatch")) {
                batch.forEach(this::record);
                batch.clear();
            } else if (name.startsWith("execute")) {
                record(args == null ? preparedSql : (String) args[0]);
            }
            return result;
        });
    }

    private void record(String sql) {
        List<String> sqls = current.get();
        if (sqls != null) {
            sqls.add(sql);
        }
    }

    private interface AfterCall {
        Object apply(Method method, Object[] args, Object result);
    }

    private static <T> T proxy(Class<T> type, T target, AfterCall after) {
        InvocationHandler handler = (proxy, method, args) -> {
            // 감싼 객체끼리 비교해도 자기 자신과 같아야 한다
            if (method.getName().equals("equals")) {
                return proxy == args[0];
            }
            if (method.getName().equals("hashCode")) {
                return System.identityHashCode(proxy);
            }
            Object result;
            try {
                result = method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            return after.apply(method, args, result);
        };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
