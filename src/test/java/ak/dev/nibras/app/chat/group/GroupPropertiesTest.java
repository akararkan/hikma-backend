package ak.dev.nibras.app.chat.group;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GroupPropertiesTest {

    private static void validate(GroupProperties p) throws Exception {
        Method m = GroupProperties.class.getDeclaredMethod("validate");
        m.setAccessible(true);
        try { m.invoke(p); } catch (java.lang.reflect.InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    private static GroupProperties with(Consumer<GroupProperties> change) {
        GroupProperties p = new GroupProperties();
        change.accept(p);
        return p;
    }

    @Test
    void theSpecDefaultsAreValid() {
        GroupProperties p = new GroupProperties();
        assertThatCode(() -> validate(p)).doesNotThrowAnyException();
        assertThat(p.getMaxMembers()).isEqualTo(256);
        assertThat(p.getNameMax()).isEqualTo(64);
        assertThat(p.getDescriptionMax()).isEqualTo(500);
        assertThat(p.getEditWindowMinutes()).isEqualTo(15);
        assertThat(p.getDeleteForEveryoneHours()).isEqualTo(48);
        assertThat(p.getMaxPins()).isEqualTo(3);
        assertThat(p.getInvitationExpiryDays()).isEqualTo(3);
        assertThat(p.getAuditRetentionDays()).isEqualTo(90);
        assertThat(p.getSlowModeSeconds()).containsExactly(0, 10, 30, 60, 300);
        assertThat(p.getDisappearingSeconds()).containsExactly(0, 86_400, 604_800, 7_776_000);
        assertThat(p.getPollMinOptions()).isEqualTo(2);
        assertThat(p.getPollMaxOptions()).isEqualTo(12);
        assertThat(p.getForwardMaxTargets()).isEqualTo(5);
        assertThat(p.getDefaultHistoryMode()).isEqualTo(HistoryMode.OFF);
    }

    @Test
    void groupSizeUpTo1024IsAllowedAndBeyondIsNot() {
        assertThatCode(() -> validate(with(p -> p.setMaxMembers(1_024)))).doesNotThrowAnyException();
        assertThatThrownBy(() -> validate(with(p -> p.setMaxMembers(1_025)))).isInstanceOf(IllegalStateException.class).hasMessageContaining("max-members");
        assertThatThrownBy(() -> validate(with(p -> p.setMaxMembers(1)))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void inconsistentValuesFailStartup() {
        assertThatThrownBy(() -> validate(with(p -> { p.setNameMin(10); p.setNameMax(5); }))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> { p.setSmallGroupMax(300); p.setLargeGroupMin(257); }))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> p.setEditWindowMinutes(-1)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> p.setMaxPins(0)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> { p.setPollMinOptions(1); }))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> p.setSlowModeSeconds(List.of(10, 30))))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("include 0");
        assertThatThrownBy(() -> validate(with(p -> p.setDisappearingSeconds(List.of(86_400))))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> p.setInvitationExpiryDays(0)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> validate(with(p -> p.setFanoutBatchSize(1)))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void zeroMeansUnlimitedForTheWindows() {
        assertThatCode(() -> validate(with(p -> { p.setEditWindowMinutes(0); p.setDeleteForEveryoneHours(0); }))).doesNotThrowAnyException();
    }
}
