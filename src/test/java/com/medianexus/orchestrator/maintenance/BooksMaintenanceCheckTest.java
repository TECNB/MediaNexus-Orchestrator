package com.medianexus.orchestrator.maintenance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BooksMaintenanceCheckTest {
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final ResultSet rows = mock(ResultSet.class);

    private void setup() throws SQLException {
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(BooksMaintenanceCheck.SUMMARY)).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("medianexus");
        when(rows.getString(2)).thenReturn("db-host");
        when(rows.getInt(3)).thenReturn(3306);
        when(rows.getString(4)).thenReturn("service");
        for (int column = 5; column <= 7; column++) when(rows.getString(column)).thenReturn("0");
    }

    @Test
    void onlyFixedReadonlySummary() throws SQLException {
        setup();
        assertTrue(BooksMaintenanceCheck.clear(connection, "db-host", "service"));
        var order = inOrder(statement);
        order.verify(statement).execute("START TRANSACTION READ ONLY");
        order.verify(statement).executeQuery(BooksMaintenanceCheck.SUMMARY);
        order.verify(statement).execute("ROLLBACK");
        assertFalse(BooksMaintenanceCheck.SUMMARY.contains("LIMIT"));
        assertFalse(BooksMaintenanceCheck.SUMMARY.contains("due"));
    }

    @Test
    void wrongIdentityOrAnyWorkBlocks() throws SQLException {
        setup();
        assertFalse(BooksMaintenanceCheck.clear(connection, "other", "service"));
        for (int column = 5; column <= 7; column++) {
            setup();
            when(rows.getString(column)).thenReturn("1");
            assertFalse(BooksMaintenanceCheck.clear(connection, "db-host", "service"));
        }
    }

    @Test
    void unavailableTableRollsBack() throws SQLException {
        setup();
        when(statement.executeQuery(BooksMaintenanceCheck.SUMMARY)).thenThrow(new SQLException());
        assertThrows(SQLException.class, () -> BooksMaintenanceCheck.clear(connection, "db-host", "service"));
        verify(statement).execute("ROLLBACK");
    }

    @Test
    void onlyCurrentJavaSessionsAreAccepted() throws SQLException {
        var check = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("information_schema.PROCESSLIST"))).thenReturn(check);
        when(check.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false, true, true, false);
        when(rows.getString(1)).thenReturn("4567", "3456", "3456", "9999");
        assertTrue(BooksMaintenanceCheck.sessions(connection, "service", "3456,4567"));
        assertFalse(BooksMaintenanceCheck.sessions(connection, "service", "3456,4567"));
        assertFalse(BooksMaintenanceCheck.sessions(connection, "service", "3456,4567"));
    }

    @Test
    void frozenOnlyAcceptsOneMatchingRowAndAlwaysRollsBack() throws Exception {
        setup();
        var query = mock(PreparedStatement.class);
        when(connection.prepareStatement(BooksMaintenanceCheck.FROZEN)).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        String task = "11111111-1111-4111-8111-111111111111";
        String item = "KXO:12:34";
        when(rows.next()).thenReturn(true, false, false, true, true);
        for (int column = 5; column <= 9; column++) when(rows.getString(column)).thenReturn("1");
        assertTrue(BooksMaintenanceCheck.frozen(connection, "db-host", "service", task, item).matches("[a-f0-9]{64}"));
        verify(query).setString(1, task);
        verify(query).setString(2, item);
        verify(query).setString(eq(3), matches("[a-f0-9]{64}"));
        for (int count = 0; count < 2; count++) {
            assertThrows(IllegalStateException.class, () -> BooksMaintenanceCheck.frozen(connection, "db-host", "service", task, item));
        }
        verify(statement, times(3)).execute("START TRANSACTION READ ONLY");
        verify(statement, times(3)).execute("ROLLBACK");
    }

    @Test
    void rejectsOtherSchemasAndDriverOverrides() {
        String base = "jdbc:mysql://project-db.internal:3306/medianexus";
        assertEquals("project-db.internal", BooksMaintenanceCheck.host(base + "?useUnicode=true&serverTimezone=Asia/Shanghai"));
        assertEquals("project-db.internal", BooksMaintenanceCheck.host(base + "?serverRSAPublicKeyFile=/run/db/server.pem"));
        for (String suffix : new String[]{"_test", "?user=root", "?sessionVariables=anything", "?allowMultiQueries=true"}) {
            assertThrows(IllegalArgumentException.class, () -> BooksMaintenanceCheck.host(base + suffix));
        }
    }
}
