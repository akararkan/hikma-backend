package ak.dev.nibras.app.research.identifier;

import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class NibrasCodeBackfillTest {

    @Test
    void every_old_code_becomes_its_nibras_code_with_parameters_only() throws Exception {
        UUID a = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID b = UUID.fromString("00000000-0000-4000-8000-000000000002");

        Database db = mock(Database.class);
        JdbcConnection jdbc = mock(JdbcConnection.class);
        Connection c = mock(Connection.class);
        PreparedStatement select = mock(PreparedStatement.class);
        PreparedStatement update = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(db.getConnection()).thenReturn(jdbc);
        when(jdbc.getUnderlyingConnection()).thenReturn(c);
        when(c.prepareStatement(NibrasCodeBackfill.SELECT_PAGE)).thenReturn(select);
        when(c.prepareStatement(NibrasCodeBackfill.UPDATE_ONE)).thenReturn(update);
        when(select.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1, UUID.class)).thenReturn(a, b);
        when(rows.getLong(2)).thenReturn(1L, 42L);
        when(update.executeBatch()).thenReturn(new int[] { 1, 1 });

        NibrasCodeBackfill backfill = new NibrasCodeBackfill();
        backfill.execute(db);

        InOrder order = inOrder(update);
        order.verify(update).setString(1, "NIBRAS-BHAA-YWWG-DM51");
        order.verify(update).setObject(2, a);
        order.verify(update).setString(1, "NIBRAS-APJH-DHCM-2N1E");
        order.verify(update).setObject(2, b);
        order.verify(update).executeBatch();
        verify(select).setObject(1, NibrasCodeBackfill.FIRST);
        verify(select).setInt(2, NibrasCodeBackfill.PAGE);
        verify(c, never()).createStatement();
        verify(c, never()).commit();
        assertThat(backfill.updatedCount()).isEqualTo(2);
        assertThat(backfill.getConfirmationMessage()).contains("2 paper");
    }

    @Test
    void a_full_page_moves_the_cursor_and_asks_again() throws Exception {
        Database db = mock(Database.class);
        JdbcConnection jdbc = mock(JdbcConnection.class);
        Connection c = mock(Connection.class);
        PreparedStatement select = mock(PreparedStatement.class);
        PreparedStatement update = mock(PreparedStatement.class);
        ResultSet full = mock(ResultSet.class);
        ResultSet empty = mock(ResultSet.class);
        when(db.getConnection()).thenReturn(jdbc);
        when(jdbc.getUnderlyingConnection()).thenReturn(c);
        when(c.prepareStatement(anyString())).thenAnswer(inv -> inv.getArgument(0).equals(NibrasCodeBackfill.SELECT_PAGE) ? select : update);
        when(select.executeQuery()).thenReturn(full, empty);
        int[] left = { NibrasCodeBackfill.PAGE };
        when(full.next()).thenAnswer(inv -> left[0]-- > 0);
        long[] seq = { 0 };
        when(full.getObject(1, UUID.class)).thenAnswer(inv -> new UUID(0L, seq[0] + 1));
        when(full.getLong(2)).thenAnswer(inv -> ++seq[0]);
        when(empty.next()).thenReturn(false);
        when(update.executeBatch()).thenReturn(new int[NibrasCodeBackfill.PAGE]);

        new NibrasCodeBackfill().execute(db);

        verify(select, times(2)).executeQuery();
        verify(select).setObject(1, new UUID(0L, NibrasCodeBackfill.PAGE));   // the last id of the first page
        verify(update, times(NibrasCodeBackfill.PAGE)).addBatch();
        verify(update, never()).setString(anyInt(), (String) isNull());
    }
}
