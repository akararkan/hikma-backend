package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.UUID;

/**
 * {@code decideGuestBudget} as ONE atomic Redis script over two sorted sets (score = time in ms): drop stamps at or before now-window,
 * refuse when a counter is full (and record NOTHING), else record both. Same numbers and same maths as the Java original, which is
 * the oracle of the unit tests.
 */
public class RedisGuestBudgetStore implements GuestBudgetStore {

    static final String LUA = """
            local now = tonumber(ARGV[1])
            local win = tonumber(ARGV[2])
            local ipMax = tonumber(ARGV[3])
            local devMax = tonumber(ARGV[4])
            local member = ARGV[5]
            local function check(key, max)
              redis.call('ZREMRANGEBYSCORE', key, '-inf', now - win)
              local n = redis.call('ZCARD', key)
              if n >= max then
                local o = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
                local oldest = tonumber(o[2])
                return {0, math.max(1, oldest + win - now)}
              end
              return {1, 0}
            end
            local a = check(KEYS[1], ipMax)
            local b = {1, 0}
            if #KEYS > 1 then b = check(KEYS[2], devMax) end
            if a[1] == 1 and b[1] == 1 then
              redis.call('ZADD', KEYS[1], now, member)
              redis.call('PEXPIRE', KEYS[1], win)
              if #KEYS > 1 then
                redis.call('ZADD', KEYS[2], now, member)
                redis.call('PEXPIRE', KEYS[2], win)
              end
              return {1, 0}
            end
            return {0, math.max(a[2], b[2])}
            """;

    private final StringRedisTemplate redis;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> script = new DefaultRedisScript<>(LUA, List.class);

    public RedisGuestBudgetStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Decision decide(GuestRules.BudgetKind kind, String ipKey, String devKey, long nowMs) {
        GuestRules.Budget b = GuestRules.GUEST_BUDGETS.get(kind);
        List<String> keys = devKey == null ? List.of(ipKey) : List.of(ipKey, devKey);
        int ipMax = devKey == null ? b.perIpNoDevice() : b.perIp();
        List<Object> r = (List<Object>) redis.execute(script, keys, Long.toString(nowMs), Long.toString(b.windowMs()), Integer.toString(ipMax),
                Integer.toString(b.perDevice()), nowMs + ":" + UUID.randomUUID().toString().substring(0, 8));
        if (r == null || r.size() < 2) throw new IllegalStateException("budget script returned nothing");
        boolean allowed = ((Number) r.get(0)).longValue() == 1L;
        return new Decision(allowed, ((Number) r.get(1)).longValue());
    }
}
