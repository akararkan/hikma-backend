package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ActivitySettingsServiceTest {

    final UUID me = UUID.randomUUID();
    final ActivitySettingsStore store = mock(ActivitySettingsStore.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    final ActivitySettingsService svc = new ActivitySettingsService(store, redis);

    @Test void autoDeleteDaysAcceptsOnlyNull30_90_180_365() {
        ActivityDtos.Settings cur = ActivityDtos.Settings.DEFAULT;
        for (int ok : List.of(30, 90, 180, 365)) {
            assertEquals(ok, ActivitySettingsService.parse(cur, Map.of("autoDeleteDays", ok)).autoDeleteDays());
        }
        assertEquals(365, ActivitySettingsService.parse(cur, Map.of("autoDeleteDays", 365L)).autoDeleteDays());
        Map<String, Object> nul = new HashMap<>();
        nul.put("autoDeleteDays", null);
        assertNull(ActivitySettingsService.parse(new ActivityDtos.Settings(false, 90), nul).autoDeleteDays());

        for (Object bad : List.of(0, 1, 7, 31, 60, 366, -30, 30.0, 30.5, "30", true, List.of(30), 4_294_967_326L)) {
            AppException ex = assertThrows(AppException.class,
                    () -> ActivitySettingsService.parse(cur, Map.of("autoDeleteDays", bad)), "rejects " + bad);
            assertEquals(400, ex.getStatus().value());
            assertEquals("INVALID_RANGE", ex.getErrorCode());
        }
    }

    @Test void historyPausedMustBeABooleanAndMissingFieldsKeepTheirValue() {
        ActivityDtos.Settings cur = new ActivityDtos.Settings(true, 180);
        assertEquals(cur, ActivitySettingsService.parse(cur, Map.of()));
        assertEquals(cur, ActivitySettingsService.parse(cur, null));
        assertEquals(new ActivityDtos.Settings(false, 180), ActivitySettingsService.parse(cur, Map.of("historyPaused", false)));
        assertThrows(AppException.class, () -> ActivitySettingsService.parse(cur, Map.of("historyPaused", "yes")));
        Map<String, Object> nul = new HashMap<>();
        nul.put("historyPaused", null);
        assertThrows(AppException.class, () -> ActivitySettingsService.parse(cur, nul));
    }

    @Test void putStoresEvictsTheCacheAndDropsTheCountCache() {
        when(store.find(me)).thenReturn(Optional.empty(), Optional.of(new ActivityDtos.Settings(true, 30)));
        assertFalse(svc.get(me).historyPaused());
        ActivityDtos.Settings saved = svc.update(me, Map.of("historyPaused", true, "autoDeleteDays", 30));
        assertEquals(new ActivityDtos.Settings(true, 30), saved);
        verify(store).upsert(me, true, 30);
        verify(redis).evictCounts(me);
        assertTrue(svc.isHistoryPaused(me), "the PUT is visible at once on this instance");
    }

    @Test void theWritePathReadsThroughTheCache() {
        when(store.find(me)).thenReturn(Optional.of(new ActivityDtos.Settings(true, null)));
        for (int i = 0; i < 50; i++) assertTrue(svc.isHistoryPaused(me));
        verify(store, times(1)).find(me);
    }

    @Test void aNullAutoDeleteDaysColumnReadsAsNullNotZero() throws Exception {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getBoolean(1)).thenReturn(false);
        when(rs.getObject(2, Integer.class)).thenReturn(null);
        when(rs.getInt(2)).thenReturn(0);
        assertEquals(new ActivityDtos.Settings(false, null), ActivitySettingsStore.settingsRow(rs));
        when(rs.getObject(2, Integer.class)).thenReturn(90);
        assertEquals(new ActivityDtos.Settings(false, 90), ActivitySettingsStore.settingsRow(rs));
    }

    @Test void unreadableSettingFailsClosed() {
        when(store.find(me)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        assertTrue(svc.isHistoryPaused(me));
        assertFalse(svc.isHistoryPaused(null));
        verify(store, never()).upsert(any(), anyBoolean(), any());
    }
}
