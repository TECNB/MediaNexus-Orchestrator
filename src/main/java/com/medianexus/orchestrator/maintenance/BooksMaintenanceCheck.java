package com.medianexus.orchestrator.maintenance;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

public final class BooksMaintenanceCheck {
    private static final Pattern URL = Pattern.compile(
            "jdbc:mysql://([a-z0-9][a-z0-9._-]*):3306/medianexus(?:\\?(.+))?");
    private static final Pattern OPTION = Pattern.compile(
            "(useUnicode|characterEncoding|useSSL|allowPublicKeyRetrieval|serverTimezone|connectionTimeZone|"
                    + "useServerPrepStmts|rewriteBatchedStatements|zeroDateTimeBehavior|sslMode)=[a-zA-Z0-9%_/+-]+");
    static final String SUMMARY = """
            SELECT DATABASE(), @@hostname, @@port, SUBSTRING_INDEX(CURRENT_USER(), '@', 1),
              (SELECT COUNT(*) FROM books_task_items WHERE source='KXO' OR state NOT IN ('DONE','FAILED','BLOCKED')),
              (SELECT COUNT(*) FROM books_manual_kxo),
              (SELECT COUNT(*) FROM books_manga_subscription WHERE follow_enabled OR auto_download)
            """;

    static final String FROZEN = """
            SELECT DATABASE(), @@hostname, @@port, SUBSTRING_INDEX(CURRENT_USER(), '@', 1),
                   i.owner_id, i.request_key, i.created_at, i.download_ms, i.version
            FROM books_task_items i JOIN books_manual_kxo g ON g.task_id=i.task_id AND g.owner_id=i.owner_id
            WHERE i.task_id=? AND i.item_id=? AND i.selection_key=? AND i.ordinal=1 AND i.source='KXO'
              AND i.stage='DOWNLOAD' AND i.state='VERIFY' AND i.due=9223372036854775807 AND i.started=0
              AND i.version=4 AND i.replace_existing=0 AND i.artifact_id IS NULL AND i.size_bytes IS NULL
              AND i.download_ms>0 AND i.inspect_ms=0 AND i.publish_ms=0 AND i.refresh_ms=0 AND i.refresh_attempts=0
              AND (SELECT COUNT(*) FROM books_task_items WHERE task_id=i.task_id OR source='KXO'
                   OR state NOT IN ('DONE','FAILED','BLOCKED'))=1
              AND (SELECT COUNT(*) FROM books_manual_kxo)=1
              AND EXISTS(SELECT 1 FROM users WHERE id=i.owner_id AND user_role='ADMIN')
              AND NOT EXISTS(SELECT 1 FROM books_manga_subscription WHERE follow_enabled OR auto_download)
            """;

    private BooksMaintenanceCheck() {}

    public static void main(String[] args) {
        try {
            if ((args.length != 3 && args.length != 5) || !"true".equals(System.getenv("BOOKS_READ_ONLY"))) throw new IllegalStateException();
            String url = System.getenv("MEDIANEXUS_DB_URL");
            String user = System.getenv("MEDIANEXUS_DB_USERNAME");
            String password = System.getenv("MEDIANEXUS_DB_PASSWORD");
            if (user == null || user.isBlank() || "root".equalsIgnoreCase(user) || password == null || password.isBlank()) {
                throw new IllegalStateException();
            }
            InetAddress[] resolved = InetAddress.getAllByName(host(url));
            if (resolved.length != 1 || !resolved[0].getHostAddress().equals(args[0])) throw new IllegalStateException();
            DriverManager.setLoginTimeout(5);
            try (Connection connection = DriverManager.getConnection(url, user, password)) {
                if (!sessions(connection, user, args[2])) throw new IllegalStateException();
                if (args.length == 5) {
                    String proof = frozen(connection, args[1], user, args[3], args[4]);
                    System.out.println("BOOKS_FROZEN_V1 " + proof);
                    return;
                }
                if (!clear(connection, args[1], user)) throw new IllegalStateException();
            }
            System.out.println("BOOKS_MAINTENANCE_V1 CLEAR");
        } catch (Exception failure) {
            System.err.println("BOOKS_MAINTENANCE_UNCONFIRMED");
            System.exit(1);
        }
    }

    private static String digest(String value) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static String frozen(Connection connection, String hostname, String user, String task, String item) throws Exception {
        if (!java.util.UUID.fromString(task).toString().equals(task) || !item.matches("KXO:[1-9][0-9]{0,11}:[1-9][0-9]{0,11}")) {
            throw new IllegalArgumentException();
        }
        try (var transaction = connection.createStatement(); var query = connection.prepareStatement(FROZEN)) {
            transaction.setQueryTimeout(5);
            query.setQueryTimeout(5);
            query.setString(1, task);
            query.setString(2, item);
            query.setString(3, digest("\"" + item + "\""));
            transaction.execute("START TRANSACTION READ ONLY");
            try (var rows = query.executeQuery()) {
                if (!rows.next() || !"medianexus".equals(rows.getString(1)) || !hostname.equals(rows.getString(2))
                        || rows.getInt(3) != 3306 || !user.equals(rows.getString(4))) throw new IllegalStateException();
                String proof = digest(String.join(":", task, item, rows.getString(5), rows.getString(6),
                        rows.getString(7), rows.getString(8), rows.getString(9)));
                if (rows.next()) throw new IllegalStateException();
                return proof;
            } finally {
                transaction.execute("ROLLBACK");
            }
        }
    }

    static String host(String url) {
        var match = URL.matcher(url);
        if (!match.matches()) throw new IllegalArgumentException();
        if (match.group(2) != null) {
            for (String option : match.group(2).split("&", -1)) {
                if (!OPTION.matcher(option).matches()
                        && !option.matches("serverRSAPublicKeyFile=/(?:[A-Za-z0-9_-]+/)+[A-Za-z0-9_.-]+\\.pem")) {
                    throw new IllegalArgumentException();
                }
            }
        }
        return match.group(1);
    }

    static boolean sessions(Connection connection, String user, String ports) throws SQLException {
        var expected = new HashSet<>(Set.of(ports.split(",", -1)));
        try (var statement = connection.prepareStatement("""
                SELECT SUBSTRING_INDEX(HOST, ':', -1) FROM information_schema.PROCESSLIST
                WHERE USER = ? AND ID <> CONNECTION_ID()
                """)) {
            statement.setString(1, user);
            statement.setQueryTimeout(5);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (!expected.remove(rows.getString(1))) return false;
                }
                return expected.isEmpty();
            }
        }
    }

    static boolean clear(Connection connection, String hostname, String user) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            statement.execute("START TRANSACTION READ ONLY");
            try (var rows = statement.executeQuery(SUMMARY)) {
                return rows.next() && "medianexus".equals(rows.getString(1)) && hostname.equals(rows.getString(2))
                        && rows.getInt(3) == 3306 && user.equals(rows.getString(4))
                        && "0".equals(rows.getString(5)) && "0".equals(rows.getString(6)) && "0".equals(rows.getString(7))
                        && !rows.next();
            } finally {
                statement.execute("ROLLBACK");
            }
        }
    }
}
