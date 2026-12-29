package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.guest.rules.GuestRules.BudgetKind;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Lua script against the Java oracle, on a real Redis when one answers on localhost:6379 (skipped otherwise). Keys use the shared prefix
 * {@code g:} plus {@code test:} and a random part, and expire after the 60 s window, so nothing of the owner's data is touched.
 */
class RedisGuestBudgetStoreLiveTest {

    @Test
    void luaScriptMatchesTheJavaOracleOnRandomTraffic() {
        LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6379));
        f.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(f);
        try {
            try {
                redis.opsForValue().get("g:test:ping");
            } catch (Exception e) {
                Assumptions.abort("no Redis on localhost:6379");
            }
            RedisGuestBudgetStore lua = new RedisGuestBudgetStore(redis);
            Random rnd = new Random(7);
            for (BudgetKind kind : BudgetKind.values()) {
                for (boolean withDev : new boolean[]{true, false}) {
                    String tag = UUID.randomUUID().toString().substring(0, 8);
                    String ip = "g:test:" + tag + ":ip", dev = withDev ? "g:test:" + tag + ":dev" : null;
                    List<Long> ipS = new ArrayList<>(), devS = withDev ? new ArrayList<>() : null;
                    long now = System.currentTimeMillis();
                    int mismatches = 0;
                    for (int i = 0; i < 160; i++) {
                        now += rnd.nextInt(3);                      // fast burst, all inside the window
                        GuestRules.BudgetDecision d = GuestRules.decideGuestBudget(kind, ipS, devS, now);
                        GuestBudgetStore.Decision r = lua.decide(kind, ip, dev, now);
                        if (d.allowed() != r.allowed()) mismatches++;
                        ipS = new ArrayList<>(d.ipStamps());
                        if (withDev) devS = new ArrayList<>(d.deviceStamps());
                    }
                    assertThat(mismatches).as("%s dev=%s", kind, withDev).isZero();
                    redis.delete(ip);
                    if (dev != null) redis.delete(dev);
                }
            }
        } finally {
            f.destroy();
        }
    }
}
