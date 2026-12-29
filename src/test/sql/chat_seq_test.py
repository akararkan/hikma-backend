#!/usr/bin/env python3
"""
SQL tests for change set 034 (chat numbering, durable idempotency) and the atomic read marker.
nibras-mobile docs/chat/BRIEF.md §15 and Appendix D, reconciled with the real schema.

It runs the REAL SQL: the conversations / conversation_members definitions from the baseline, the 034 change set
and its rollback, and the statements copied out of ChatSeqStore.java and ConversationMemberRepository.java at run
time (so a changed query is what gets tested). Standard library only; talks to PostgreSQL through `psql`.

It creates its OWN throwaway database (nibras_chat_seq_test_<pid>) on the local server and drops it at the end.
It never touches any other database. Usage:  python3 -I src/test/sql/chat_seq_test.py   (PGHOST etc. optional)
"""
import os, re, subprocess, sys, time, uuid

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..', '..'))
DB = f"nibras_chat_seq_test_{os.getpid()}"
OK = FAIL = 0

def read(rel): return open(os.path.join(ROOT, rel), encoding='utf-8').read()

def psql(script, db=DB, check=True):
    r = subprocess.run(['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-At', '-F', '|', '-d', db, '-f', '-'],
                       input=script, capture_output=True, text=True)
    if check and r.returncode != 0: raise RuntimeError(r.stderr.strip()[:400])
    return r

def rows(script): return [l for l in psql(script).stdout.splitlines() if l != '']
def one(script):
    r = rows(script); return r[0] if r else None

def check(name, cond, extra=''):
    global OK, FAIL
    if cond: OK += 1; print('PASS', name)
    else: FAIL += 1; print('FAIL', name, extra)

# ── the real SQL ──────────────────────────────────────────────────────────────────────────────────────────────────
base = read('src/main/resources/db/changelog/sql/001-baseline-schema.sql')
def table(name):
    m = re.search(r'create table %s \((.*?)\n    \);' % name, base, re.S); assert m, name
    return 'create table %s (%s\n);' % (name, m.group(1))
yml = read('src/main/resources/db/changelog/changes/034-chat-seq.yaml')
fwd = re.search(r'sql: \|\n(.*?)\n      rollback:', yml, re.S).group(1)
back = re.search(r'rollback:.*?sql: \|\n(.*)$', yml, re.S).group(1)

store = read('src/main/java/ak/dev/nibras/app/chat/seq/ChatSeqStore.java')
strings = re.findall(r'"""\n(.*?)"""', store, re.S) + re.findall(r'"((?:SELECT|UPDATE|INSERT)[^"]*)"', store)
def q(marker):
    hits = [s for s in strings if marker in s]; assert len(hits) == 1, (marker, len(hits)); return hits[0]
Q_EXISTING = q('SELECT seq FROM chat_message_seq WHERE message_id')
Q_BUMP     = q('UPDATE conversations SET last_seq')
Q_INSERT   = q('INSERT INTO chat_message_seq')
Q_AFTER    = q('seq > :after')
Q_LAST     = q('SELECT last_seq FROM conversations')
Q_CLAIM    = q('INSERT INTO chat_message_client_ids')
Q_EARLIER  = q('SELECT message_id FROM chat_message_client_ids')
repo = read('src/main/java/ak/dev/nibras/app/chat/repository/ConversationMemberRepository.java')
Q_READ = re.search(r'@Query\("""((?:(?!""").)*?)"""\)\s*int advanceReadMarker', repo, re.S).group(1)

def bind(sql, **p):
    def lit(v):
        if isinstance(v, str) and v.startswith(':'): return v          # a psql variable (\gset)
        if isinstance(v, (int,)): return str(v)
        return "'" + str(v).replace("'", "''") + "'"
    return re.sub(r'(?<![:\w]):([a-z_]+)\b', lambda m: lit(p[m.group(1)]), sql).strip().rstrip(';') + ';'

def assign_script(cid, mid):
    """ChatSeqStore.assign as one transaction body: existing? else bump + insert (same order as the Java)."""
    return (bind(Q_EXISTING, mid=mid) + '\n'
            + bind(Q_BUMP, cid=cid).rstrip(';') + ' \\gset\n'   # no ';' first: \\gset would run it twice
            + bind(Q_INSERT, cid=cid, seq=':last_seq', mid=mid) + '\nSELECT :last_seq;\n')

def assign(cid, mid):
    ex = rows(bind(Q_EXISTING, mid=mid))
    if ex: return int(ex[0])
    return int(rows('BEGIN;\n' + assign_script(cid, mid) + 'COMMIT;')[-1])

def new_conv(last_message_id=None):
    cid = str(uuid.uuid4())
    psql(f"""INSERT INTO conversations (id, type, owner_id, member_count, created_at, updated_at, last_message_id)
             VALUES ('{cid}', 'GROUP', '{uuid.uuid4()}', 2, now(), now(), {last_message_id if last_message_id is not None else 'NULL'});""")
    return cid

def new_member(cid, read=0, delivered=0, unread=0):
    uid = str(uuid.uuid4())
    psql(f"""INSERT INTO conversation_members (conversation_id, user_id, archived, pinned, unread_count, created_at,
             joined_at, last_read_message_id, last_delivered_message_id, role, updated_at, status)
             VALUES ('{cid}', '{uid}', false, false, {unread}, now(), now(), {read}, {delivered}, 'MEMBER', now(), 'ACTIVE');""")
    return uid

def member(cid, uid):
    return rows(f"SELECT last_read_message_id, last_delivered_message_id, unread_count FROM conversation_members "
                f"WHERE conversation_id='{cid}' AND user_id='{uid}';")[0].split('|')

def main():
    subprocess.run(['createdb', DB], check=True)
    try:
        psql(table('conversations') + '\n' + table('conversation_members'))
        # ── migration
        psql(fwd); check('034 applies', one("SELECT count(*) FROM pg_tables WHERE tablename IN ('chat_message_seq','chat_message_client_ids');") == '2')
        psql(fwd); check('034 is re-runnable (IF NOT EXISTS)', True)
        psql(back); check('rollback removes everything', one("SELECT count(*) FROM pg_tables WHERE tablename LIKE 'chat_message_%';") == '0'
                          and one("SELECT count(*) FROM information_schema.columns WHERE table_name='conversations' AND column_name='last_seq';") == '0')
        psql(fwd); check('034 re-applies after rollback', True)

        # ── numbering
        a, b = new_conv(), new_conv()
        got = [assign(a, 1000 + i) for i in range(5)]
        check('numbers start at 1 and have no holes', got == [1, 2, 3, 4, 5], got)
        check('each conversation counts on its own', assign(b, 2000) == 1)
        check('numbering the same message twice keeps its number', assign(a, 1002) == 3)
        check('the counter matches the rows', one(f"SELECT last_seq FROM conversations WHERE id='{a}';") == '5')
        # rollback leaves no hole
        psql('BEGIN;\n' + assign_script(a, 1100) + 'ROLLBACK;')
        check('a rolled-back send leaves no hole', assign(a, 1101) == 6)
        # concurrency: two senders in one conversation, the first holds its transaction open
        p1 = subprocess.Popen(['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-At', '-d', DB, '-f', '-'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        p1.stdin.write('BEGIN;\n' + assign_script(a, 1200) + 'SELECT pg_sleep(1.2);\nCOMMIT;\n'); p1.stdin.close()
        time.sleep(0.3)
        t0 = time.time(); second = assign(a, 1201); waited = time.time() - t0
        first = int([l for l in p1.stdout.read().splitlines() if l.strip()][0]); p1.wait()
        check('concurrent sends get consecutive, distinct numbers', sorted([first, second]) == [7, 8], (first, second))
        check('the second sender waited for the first (row lock)', waited > 0.5, round(waited, 2))
        check('one number per message (unique message_id)', psql(bind(Q_INSERT, cid=a, seq=99, mid=1000), check=False).returncode != 0)
        check('numbers are positive (CHECK)', psql(bind(Q_INSERT, cid=a, seq=0, mid=1300), check=False).returncode != 0)

        # ── catch-up
        page = rows(bind(Q_AFTER, cid=a, after=2, n=3 + 1))
        check('after: oldest first, strictly after the cursor', [r.split('|')[0] for r in page] == ['3', '4', '5', '6'], page)
        check('after: limit+1 row tells hasMore', len(page) == 4)
        check('after: the end of the log is empty', rows(bind(Q_AFTER, cid=a, after=8, n=11)) == [])
        check('after: other conversations never leak in', all(r.split('|')[1] != '2000' for r in rows(bind(Q_AFTER, cid=a, after=0, n=100))))
        check('last_seq read', one(bind(Q_LAST, cid=a)) == '8')

        # ── durable idempotency
        s = str(uuid.uuid4()); key = 'abcDEF_123-xyz'
        check('first claim owns the key', one(bind(Q_CLAIM, cid=a, sid=s, client=key, mid=5000)) == '5000')
        check('second claim gets nothing back', one(bind(Q_CLAIM, cid=a, sid=s, client=key, mid=5001)) is None)
        check('...and finds the first message', one(bind(Q_EARLIER, cid=a, sid=s, client=key)) == '5000')
        check('the key is per conversation', one(bind(Q_CLAIM, cid=b, sid=s, client=key, mid=5002)) == '5002')
        check('the key is per sender', one(bind(Q_CLAIM, cid=a, sid=str(uuid.uuid4()), client=key, mid=5003)) == '5003')
        # concurrent identical sends: the second waits, then sees the first
        k2 = 'concurrent-key-01'
        p2 = subprocess.Popen(['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-At', '-d', DB, '-f', '-'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        p2.stdin.write('BEGIN;\n' + bind(Q_CLAIM, cid=a, sid=s, client=k2, mid=6000) + '\nSELECT pg_sleep(1);\nCOMMIT;\n'); p2.stdin.close()
        time.sleep(0.3)
        lost = one(bind(Q_CLAIM, cid=a, sid=s, client=k2, mid=6001)); p2.wait()
        check('a concurrent duplicate waits and does not get the key', lost is None)
        check('...and is answered with the first message', one(bind(Q_EARLIER, cid=a, sid=s, client=k2)) == '6000')
        # a failed first send (rolled back) frees the key
        psql('BEGIN;\n' + bind(Q_CLAIM, cid=a, sid=s, client='rolled-back-01', mid=7000) + '\nROLLBACK;')
        check('a rolled-back send frees its key for the retry', one(bind(Q_CLAIM, cid=a, sid=s, client='rolled-back-01', mid=7001)) == '7001')
        # cascade
        c = new_conv(); assign(c, 8000); psql(bind(Q_CLAIM, cid=c, sid=s, client='cascade-key-1', mid=8000))
        psql(f"DELETE FROM conversations WHERE id='{c}';")
        check('deleting a conversation removes its numbers and keys',
              one(f"SELECT count(*) FROM chat_message_seq WHERE conversation_id='{c}';") == '0'
              and one(f"SELECT count(*) FROM chat_message_client_ids WHERE conversation_id='{c}';") == '0')

        # ── read marker
        r = new_conv(last_message_id=500); u = new_member(r, read=100, delivered=100, unread=7)
        check('read moves forward', one(bind(Q_READ, cid=r, uid=u, mid=300) + "\nSELECT 'x';") is not None and member(r, u)[0] == '300')
        check('read implies delivered', member(r, u)[1] == '300')
        check('a partial read keeps the unread count', member(r, u)[2] == '7')
        psql(bind(Q_READ, cid=r, uid=u, mid=200)); check('read never goes back', member(r, u)[0] == '300')
        psql(bind(Q_READ, cid=r, uid=u, mid=999999)); check('read is capped at the last message', member(r, u)[0] == '500')
        check('reading to the end clears unread', member(r, u)[2] == '0')
        res = psql(bind(Q_READ, cid=r, uid=u, mid=500).rstrip(';') + ' RETURNING 1;')
        check('no change reports 0 rows', res.stdout.strip() == '')
        # column-limited: a concurrent unread bump is not overwritten by a partial read
        psql(f"UPDATE conversations SET last_message_id = 900 WHERE id='{r}';")
        psql(f"UPDATE conversation_members SET unread_count = unread_count + 4, status = 'REMOVED' WHERE conversation_id='{r}' AND user_id='{u}';")
        psql(bind(Q_READ, cid=r, uid=u, mid=600))
        st = one(f"SELECT unread_count, status FROM conversation_members WHERE conversation_id='{r}' AND user_id='{u}';")
        check('a read never overwrites other columns (unread bump, removal)', st == '4|REMOVED', st)
        d = new_conv(last_message_id=None); w = new_member(d)
        psql(bind(Q_READ, cid=d, uid=w, mid=50)); check('an empty conversation cannot be read ahead', member(d, w)[0] == '0')
        e = new_conv(last_message_id=500); x = new_member(e, read=0, delivered=450)
        psql(bind(Q_READ, cid=e, uid=x, mid=300)); check('delivered never goes back on read', member(e, x)[1] == '450')
    finally:
        subprocess.run(['dropdb', '--if-exists', DB], check=False)
    print(f'\n{OK} passed, {FAIL} failed')
    sys.exit(1 if FAIL else 0)

if __name__ == '__main__':
    main()
