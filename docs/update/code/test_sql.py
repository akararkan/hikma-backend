"""test_sql.py — runs app_update.sql on a THROWAWAY database and checks every constraint with good and bad rows, then runs rollback.sql.
Usage: PGDATABASE=<a database whose name contains test, tmp, scratch or throwaway> python3 test_sql.py   (add --mutants to break the SQL on purpose)
Needs: pip install psycopg2-binary.  It creates and drops the two tables only, and refuses to start on any other database name."""
import os, re, sys, pathlib
import psycopg2

HERE = pathlib.Path(__file__).parent
DB = os.environ.get('PGDATABASE', '')
if not re.search(r'test|tmp|scratch|throwaway', DB):
    sys.exit('refusing to run: PGDATABASE must contain test, tmp, scratch or throwaway')
SQL = (HERE / 'app_update.sql').read_text()
ROLLBACK = (HERE / 'rollback.sql').read_text()

BASE = dict(platform="'android'", latest="'2.0.0'", min_supported="'1.0.0'", updated_by="'t'")
def ins(**o):
    d = {**BASE, **o}
    return f"INSERT INTO app_version_policy ({', '.join(d)}) VALUES ({', '.join(d.values())})"

GOOD = [
    ('minimal row', ins()),
    ('ios row', ins(platform="'ios'")),
    ('all fields', ins(recommended="'1.9.0'", blocked="ARRAY['1.6.0','1.6.1']", next_min_version="'1.8.0'", next_min_after_ms='1790000000000', min_os="'13'", rollout_percent='40', require_version_header='true', notes='\'{"en":["a"],"ckb":["b"]}\'')),
    ('rollout 0', ins(rollout_percent='0')), ('rollout 100', ins(rollout_percent='100')),
    ('four-part version', ins(latest="'99999.99999.99999.99999'")),
    ('50 blocked', ins(blocked="ARRAY(SELECT '1.0.' || g FROM generate_series(1,50) g)")),
    ('next min at time 0', ins(next_min_version="'1.5'", next_min_after_ms='0')),
]
BAD = [
    ('platform web', ins(platform="'web'")), ('platform empty', ins(platform="''")),
    ('rollout 101', ins(rollout_percent='101')), ('rollout -1', ins(rollout_percent='-1')),
    ('51 blocked', ins(blocked="ARRAY(SELECT '1.0.' || g FROM generate_series(1,51) g)")),
    ('next version without time', ins(next_min_version="'1.8.0'")), ('next time without version', ins(next_min_after_ms='5')),
    ('next time negative', ins(next_min_version="'1.8.0'", next_min_after_ms='-1')),
    ('notes is an array', ins(notes="'[]'")), ('notes too big', ins(notes="jsonb_build_object('en', repeat('x', 9000))")),
    ('latest letters', ins(latest="'v2'")), ('latest leading zero', ins(latest="'01.2'")), ('latest later leading zero', ins(latest="'1.02'")), ('latest five parts', ins(latest="'1.2.3.4.5'")), ('latest six digits', ins(latest="'100000'")),
    ('latest trailing newline', ins(latest="E'2.0.0\\n'")), ('latest empty', ins(latest="''")),
    ('min_supported bad', ins(min_supported="'1.x'")), ('recommended bad', ins(recommended="'1..2'")), ('next version bad', ins(next_min_version="'x'", next_min_after_ms='1')),
    ('min_os bad', ins(min_os="'13a'")), ('latest null', ins(latest='NULL')), ('min_supported null', ins(min_supported='NULL')), ('updated_by null', ins(updated_by='NULL')),
]

def run(sql_text, rollback_text, quiet=False):
    """Returns a list of failures (empty = all good)."""
    fails = []
    con = psycopg2.connect(''); con.autocommit = True; cur = con.cursor()
    cur.execute(rollback_text)
    try:
        cur.execute(sql_text)
    except Exception as e:
        con.close(); return [f'SQL does not run: {str(e).splitlines()[0]}']
    for name, q in GOOD:
        cur.execute('DELETE FROM app_version_policy')
        try: cur.execute(q)
        except Exception as e: fails.append(f'good row refused: {name}: {str(e).splitlines()[0]}')
    for name, q in BAD:
        cur.execute('DELETE FROM app_version_policy')
        try: cur.execute(q); fails.append(f'bad row accepted: {name}')
        except psycopg2.Error: pass
    cur.execute('DELETE FROM app_version_policy')
    try: cur.execute(ins())
    except psycopg2.Error as e: fails.append(f'the plain row is refused: {str(e).splitlines()[0]}')
    try: cur.execute(ins()); fails.append('two rows for one platform accepted')
    except psycopg2.Error: pass
    cur.execute("INSERT INTO app_version_policy_audit (platform, changed_by, before, after) VALUES ('android', 't', NULL, '{}'::jsonb)")
    try: cur.execute("INSERT INTO app_version_policy_audit (platform, changed_by, after) VALUES ('android', 't', NULL)"); fails.append('audit row without "after" accepted')
    except psycopg2.Error: pass
    cur.execute("SELECT count(*) FROM pg_indexes WHERE indexname = 'avp_audit_platform_time'"); n = cur.fetchone()[0]
    if n != 1: fails.append('audit index missing')
    cur.execute(rollback_text)
    cur.execute("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('app_version_policy','app_version_policy_audit')")
    if cur.fetchone()[0] != 0: fails.append('rollback left a table behind')
    con.close()
    if not quiet: print(f'{len(GOOD)} good rows, {len(BAD)} bad rows, 4 structure checks:', 'all pass' if not fails else fails)
    return fails

MUTANTS = [
    ("platform list", "CHECK (platform IN ('ios', 'android'))", "CHECK (platform IN ('ios', 'android', 'web'))"),
    ("platform check gone", "CHECK (platform IN ('ios', 'android'))", ""),
    ("platform primary key", "platform               text        PRIMARY KEY", "platform               text"),
    ("rollout low", "rollout_percent BETWEEN 0 AND 100", "rollout_percent BETWEEN 1 AND 100"),
    ("rollout high", "rollout_percent BETWEEN 0 AND 100", "rollout_percent BETWEEN 0 AND 101"),
    ("rollout low gone", "rollout_percent BETWEEN 0 AND 100", "rollout_percent <= 100"),
    ("rollout high gone", "rollout_percent BETWEEN 0 AND 100", "rollout_percent >= 0"),
    ("blocked limit", "cardinality(blocked) <= 50", "cardinality(blocked) <= 51"),
    ("blocked limit low", "cardinality(blocked) <= 50", "cardinality(blocked) <= 49"),
    ("blocked limit gone", "CHECK (cardinality(blocked) <= 50)", "CHECK (true)"),
    ("next pair", "(next_min_version IS NULL) = (next_min_after_ms IS NULL)", "true"),
    ("next pair one-sided", "(next_min_version IS NULL) = (next_min_after_ms IS NULL)", "(next_min_version IS NULL) OR (next_min_after_ms IS NULL)"),
    ("next time negative", "next_min_after_ms >= 0", "next_min_after_ms >= 1"),
    ("next time negative gone", "next_min_after_ms IS NULL OR next_min_after_ms >= 0", "true"),
    ("notes object", "jsonb_typeof(notes) = 'object'", "true"),
    ("notes size", "pg_column_size(notes) <= 8192", "pg_column_size(notes) <= 8192000"),
    ("notes size gone", "jsonb_typeof(notes) = 'object' AND pg_column_size(notes) <= 8192", "jsonb_typeof(notes) = 'object'"),
    ("version leading zero", "'^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),\n  CONSTRAINT avp_min ", "'^([0-9]{1,5})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),\n  CONSTRAINT avp_min "),
    ("version leading zero later", "'^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),\n  CONSTRAINT avp_min ", "'^(0|[1-9][0-9]{0,4})(\\.([0-9]{1,5})){0,3}$'),\n  CONSTRAINT avp_min "),
    ("latest anchor start", "latest        ~ '^(0|", "latest        ~ '(0|"),
    ("latest anchor end", "{0,3}$'),\n  CONSTRAINT avp_min ", "{0,3}'),\n  CONSTRAINT avp_min "),
    ("latest digits", "latest        ~ '^(0|[1-9][0-9]{0,4})", "latest        ~ '^(0|[1-9][0-9]{0,5})"),
    ("latest parts", "latest        ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'", "latest        ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,4}$'"),
    ("latest gone", "CONSTRAINT avp_latest    CHECK (latest        ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),", ""),
    ("min gone", "CONSTRAINT avp_min       CHECK (min_supported ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),", ""),
    ("recommended gone", "CONSTRAINT avp_rec       CHECK (recommended   IS NULL OR recommended ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),", ""),
    ("recommended null", "recommended   IS NULL OR recommended ~", "recommended   IS NOT NULL AND recommended ~"),
    ("next version gone", "CONSTRAINT avp_next_ver  CHECK (next_min_version IS NULL OR next_min_version ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$'),", ""),
    ("min os gone", ",\n  CONSTRAINT avp_min_os    CHECK (min_os IS NULL OR min_os ~ '^(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){0,3}$')\n", "\n"),
    ("min os null", "min_os IS NULL OR min_os ~", "min_os IS NOT NULL AND min_os ~"),
    ("latest not null", "latest                 text        NOT NULL", "latest                 text"),
    ("min not null", "min_supported          text        NOT NULL", "min_supported          text"),
    ("updated_by not null", "updated_by             text        NOT NULL", "updated_by             text"),
    ("audit after not null", "after      jsonb       NOT NULL", "after      jsonb"),
    ("audit index", "CREATE INDEX avp_audit_platform_time ON app_version_policy_audit (platform, changed_at DESC);", ""),
]

if __name__ == '__main__':
    if '--mutants' not in sys.argv:
        sys.exit(1 if run(SQL, ROLLBACK) else 0)
    base = run(SQL, ROLLBACK, quiet=True)
    if base: sys.exit(f'the real SQL fails: {base}')
    surv = []
    for name, old, new in MUTANTS:
        if SQL.count(old) != 1: print('BADPATTERN', name, SQL.count(old)); surv.append(name); continue
        f = run(SQL.replace(old, new, 1), ROLLBACK, quiet=True)
        print('CAUGHT  ' if f else 'SURVIVED', name); 
        if not f: surv.append(name)
    con = psycopg2.connect(''); con.autocommit = True; con.cursor().execute(ROLLBACK); con.close()
    print(f'{len(MUTANTS) - len(surv)} of {len(MUTANTS)} caught', 'SURVIVORS:' if surv else '', surv or '')
    sys.exit(1 if surv else 0)
