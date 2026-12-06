#!/usr/bin/env python3
"""Initiative 2, Phase 7: tools for the Redis -> Dragonfly move. Standard library only (a small RESP2 client).

  kv.py load <host:port> <n> [first=1] [ttl_s=3600]   SET ent:v1:usr-<7 digits> <entitlement JSON> EX ttl, pipelined:
                                                       the key and value shape the service caches (SYNTHETIC values)
  kv.py mem <host:port>                                one line: keys, used_memory, used_memory_rss (bytes)
  kv.py wait-sync <host:port> [timeout_s=300]          until the replica's link is up and no sync is in progress
  kv.py compare <master host:port> <replica host:port> [match=*] [--no-ttl]
                                                       every key on the master, read from both: type, value, TTL
                                                       (within 2 s), then keys only on the replica; one RESULT line.
                                                       --no-ttl: values and key sets only, for copies made by dual
                                                       writes (cache-writes BOTH), where each tier's fill draws its
                                                       own TTL jitter by design (ttl_diff=skipped)

The comparison reads both servers while they may still change: run it on a quiet master, or treat a difference as
a suspect and compare again.
"""
import random
import socket
import sys
import time


class Resp:
    def __init__(self, addr):
        host, port = addr.rsplit(':', 1)
        self.sock = socket.create_connection((host, int(port)), timeout=30)
        self.buf = b''

    @staticmethod
    def encode(*args):
        out = [b'*%d\r\n' % len(args)]
        for a in args:
            b = a if isinstance(a, bytes) else str(a).encode()
            out.append(b'$%d\r\n%s\r\n' % (len(b), b))
        return b''.join(out)

    def _line(self):
        while b'\r\n' not in self.buf:
            chunk = self.sock.recv(1 << 20)
            if not chunk:
                raise ConnectionError('closed')
            self.buf += chunk
        line, self.buf = self.buf.split(b'\r\n', 1)
        return line

    def _exact(self, n):
        while len(self.buf) < n + 2:
            chunk = self.sock.recv(1 << 20)
            if not chunk:
                raise ConnectionError('closed')
            self.buf += chunk
        data, self.buf = self.buf[:n], self.buf[n + 2:]
        return data

    def read(self):
        line = self._line()
        kind, rest = line[:1], line[1:]
        if kind == b'+':
            return rest.decode()
        if kind == b'-':
            return RuntimeError(rest.decode())
        if kind == b':':
            return int(rest)
        if kind == b'$':
            n = int(rest)
            return None if n < 0 else self._exact(n)
        if kind == b'*':
            n = int(rest)
            return None if n < 0 else [self.read() for _ in range(n)]
        raise ValueError(f'unexpected reply {line!r}')

    def pipeline(self, commands):
        self.sock.sendall(b''.join(self.encode(*c) for c in commands))
        return [self.read() for _ in commands]

    def call(self, *args):
        reply = self.pipeline([args])[0]
        if isinstance(reply, RuntimeError):
            raise reply
        return reply


def info(r, section):
    text = r.call('INFO', section).decode()
    return dict(l.split(':', 1) for l in text.splitlines() if ':' in l and not l.startswith('#'))


def entitlement_json(i, rnd):
    # The shape EntitlementCache stores (Jackson, an Entitlement record); field values are SYNTHETIC.
    tier = rnd.choice(['NONE', 'NONE', 'BRONZE', 'SILVER', 'GOLD'])
    # Spring Boot's ObjectMapper writes an Instant as an ISO-8601 string (WRITE_DATES_AS_TIMESTAMPS is off).
    ts = time.gmtime(1_700_000_000 + rnd.randrange(60_000_000))
    return ('{"userId":"usr-%07d","firstOrderEligible":%s,"repeatTier":"%s","version":%d,"updatedAt":"%s.%06dZ"}'
            % (i, 'true' if tier == 'NONE' and rnd.random() < 0.5 else 'false', tier, rnd.randrange(1, 60_000_000),
               time.strftime('%Y-%m-%dT%H:%M:%S', ts), rnd.randrange(1_000_000)))


def load(addr, n, first=1, ttl=3600):
    r, rnd, batch = Resp(addr), random.Random(20261202), []
    started = time.time()
    for i in range(first, first + n):
        batch.append(('SET', 'ent:v1:usr-%07d' % i, entitlement_json(i, rnd), 'EX', ttl))
        if len(batch) == 2000:
            errors = [x for x in r.pipeline(batch) if isinstance(x, RuntimeError)]
            if errors:
                raise errors[0]
            batch = []
    if batch:
        r.pipeline(batch)
    print(f'RESULT load addr={addr} keys={n} first={first} ttl_s={ttl} seconds={time.time() - started:.1f}')


def mem(addr):
    r = Resp(addr)
    m, k = info(r, 'memory'), r.call('DBSIZE')
    print(f"RESULT mem addr={addr} keys={k} used_memory={m.get('used_memory')} used_memory_rss={m.get('used_memory_rss')}"
          f" maxmemory_policy={m.get('maxmemory_policy')}")


def wait_sync(addr, timeout=300):
    r, started = Resp(addr), time.time()
    while time.time() - started < timeout:
        rep = info(r, 'replication')
        # Dragonfly says link "up" and no sync in progress BEFORE its full sync has started (Redis waits
        # repl-diskless-sync-delay, 5 s, first); only a master_replid shows that the sync happened.
        if (rep.get('master_link_status') == 'up' and rep.get('master_sync_in_progress', '0') == '0'
                and rep.get('master_replid', '').strip()):
            print(f'RESULT sync addr={addr} up_after_s={time.time() - started:.1f} role={rep.get("role")}')
            return
        time.sleep(0.2)
    raise SystemExit(f'replica {addr} not in sync after {timeout} s: {rep}')


VALUE = {b'string': [('GET',)], b'hash': [('HGETALL',)], b'zset': [('ZRANGE', 0, -1, 'WITHSCORES')],
         b'set': [('SMEMBERS',)], b'list': [('LRANGE', 0, -1)]}


def snapshot(r, keys):
    types = r.pipeline([('TYPE', k) for k in keys])
    cmds = []
    for k, t in zip(keys, types):
        t = t.encode() if isinstance(t, str) else t
        c = VALUE.get(t, [('EXISTS',)])[0]
        cmds.append((c[0], k) + c[1:])
        cmds.append(('PTTL', k))
    replies = r.pipeline(cmds)
    out = {}
    for i, k in enumerate(keys):
        value, pttl = replies[2 * i], replies[2 * i + 1]
        if isinstance(value, list) and types[i] in ('hash', b'hash', 'set', b'set'):
            value = sorted(value) if types[i] in ('set', b'set') else sorted(zip(value[::2], value[1::2]))
        out[k] = (types[i], value, pttl)
    return out


def compare(master, replica, match='*', check_ttl=True):
    m, s = Resp(master), Resp(replica)
    started, cursor = time.time(), b'0'
    keys = equal = missing = value_diff = type_diff = ttl_diff = 0
    examples = []
    while True:
        cursor, batch = m.call('SCAN', cursor, 'MATCH', match, 'COUNT', 2000)
        if batch:
            a, b = snapshot(m, batch), snapshot(s, batch)
            for k in batch:
                keys += 1
                (ta, va, pa), (tb, vb, pb) = a[k], b[k]
                if tb in ('none', b'none'):
                    missing += 1
                    kind = 'missing'
                elif ta != tb:
                    type_diff += 1
                    kind = 'type'
                elif va != vb:
                    value_diff += 1
                    kind = 'value'
                elif check_ttl and ((pa < 0) != (pb < 0) or abs(pa - pb) > 2000):
                    ttl_diff += 1
                    kind = 'ttl'
                else:
                    equal += 1
                    kind = None
                if kind and len(examples) < 5:
                    examples.append(f'{kind}:{k.decode()}')
        if cursor in (b'0', 0, '0'):
            break
    db_m, db_s = m.call('DBSIZE'), s.call('DBSIZE')
    print(f'RESULT compare master={master} replica={replica} match={match} keys={keys} equal={equal} missing={missing}'
          f' value_diff={value_diff} type_diff={type_diff} ttl_diff={ttl_diff if check_ttl else "skipped"}'
          f' dbsize_master={db_m} dbsize_replica={db_s}'
          f' seconds={time.time() - started:.1f} examples={examples}')


def main(argv):
    cmd, args = argv[1], argv[2:]
    if cmd == 'load':
        load(args[0], int(args[1]), *(int(a) for a in args[2:]))
    elif cmd == 'mem':
        mem(args[0])
    elif cmd == 'wait-sync':
        wait_sync(args[0], *(int(a) for a in args[1:]))
    elif cmd == 'compare':
        compare(*[a for a in args if a != '--no-ttl'], check_ttl='--no-ttl' not in args)
    else:
        raise SystemExit(__doc__)


if __name__ == '__main__':
    main(sys.argv)
