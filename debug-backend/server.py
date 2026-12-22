#!/usr/bin/env python3
"""HRWD debug probe/event backend (real-time, rotating logs).

Endpoints (all except /status require X-Hrwd-Token header or ?token=):
  POST /probe                 NDJSON event line(s) from app -> data/events*.ndjson
  POST /crash                 crash report text from app -> data/crashes.jsonl
  GET  /commands?wait=N       long-poll: pop queued debug commands for app
  POST /result                command result JSON from app -> data/results.jsonl
  POST /command               enqueue command {"cmd": "...", "args": {...}}
  GET  /events?limit=N        last N events as JSON array of strings (max 1000)
  GET  /results?limit=N       last N results as JSON array (max 1000)
  GET  /crashes?limit=N       last N crash reports as JSON array (max 1000)
  GET  /status                health + counters

All persisted logs are JSONL and keep only the latest MAX_RECORDS (1000) records.
The phone never writes debug files locally: everything comes here in real time.
"""
import json, os, threading, time, secrets
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

ROOT = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(ROOT, 'data')
os.makedirs(DATA, exist_ok=True)
TOKEN = open(os.path.join(ROOT, 'token')).read().strip()

MAX_RECORDS = 1000

LOCK = threading.Condition()
FILE_LOCK = threading.Lock()
CMD_Q = []          # list of command dicts
RESULTS = {}        # id -> result
LAST_SEEN = 0.0
NEXT_CMD_ID = 1

EVENTS_PATH = os.path.join(DATA, 'events_plain.ndjson')
EVENTS_WRAP_PATH = os.path.join(DATA, 'events.ndjson')
RESULTS_PATH = os.path.join(DATA, 'results.jsonl')
CRASHES_PATH = os.path.join(DATA, 'crashes.jsonl')


def read_records(path):
    try:
        with open(path, 'r', encoding='utf-8', errors='replace') as f:
            return [line.rstrip('\n') for line in f if line.strip()]
    except FileNotFoundError:
        return []


def write_records(path, records):
    """Atomically writes at most the last MAX_RECORDS lines."""
    records = [r for r in records if r and r.strip()][-MAX_RECORDS:]
    tmp = path + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        for r in records:
            f.write(r.rstrip('\n') + '\n')
    os.replace(tmp, path)


def append_records(path, new_records):
    new_records = [r for r in new_records if r and r.strip()]
    if not new_records:
        return
    with FILE_LOCK:
        records = read_records(path)
        records.extend(new_records)
        write_records(path, records)


def tail_records(path, limit):
    limit = max(1, min(int(limit), MAX_RECORDS))
    return read_records(path)[-limit:]


def trim_all_on_startup():
    for path in (EVENTS_PATH, EVENTS_WRAP_PATH, RESULTS_PATH, CRASHES_PATH):
        if os.path.exists(path):
            with FILE_LOCK:
                write_records(path, read_records(path))


trim_all_on_startup()
EVENT_COUNT = len(read_records(EVENTS_PATH))
CRASH_COUNT = len(read_records(CRASHES_PATH))


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, fmt, *args):
        pass  # quiet

    def _auth(self, query):
        h = self.headers.get('X-Hrwd-Token', '')
        q = (query.get('token') or [''])[0]
        return secrets.compare_digest(h, TOKEN) or secrets.compare_digest(q, TOKEN)

    def _send(self, code, body, ctype='application/json'):
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False)
        data = body.encode('utf-8') if isinstance(body, str) else body
        self.send_response(code)
        self.send_header('Content-Type', ctype + '; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Connection', 'close')
        self.end_headers()
        try:
            self.wfile.write(data)
        except BrokenPipeError:
            pass

    def _read_body(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(n) if n else b''

    def do_GET(self):
        global LAST_SEEN
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path == '/status':
            with LOCK:
                self._send(200, {
                    'ok': True, 'time': time.time(), 'last_seen': LAST_SEEN,
                    'events': EVENT_COUNT, 'crashes': CRASH_COUNT,
                    'queued_commands': len(CMD_Q), 'max_records': MAX_RECORDS,
                    'pid': os.getpid(),
                })
            return
        if not self._auth(q):
            self._send(403, {'error': 'forbidden'}); return
        if u.path == '/commands':
            wait = min(float((q.get('wait') or ['0'])[0]), 25.0)
            deadline = time.time() + wait
            with LOCK:
                while not CMD_Q:
                    rem = deadline - time.time()
                    if rem <= 0:
                        break
                    LOCK.wait(rem)
                cmds = list(CMD_Q)
                CMD_Q.clear()
            LAST_SEEN = time.time()
            self._send(200, {'commands': [{'id': c['id'], 'cmd': c['cmd'], 'args': c.get('args')} for c in cmds]})
            return
        if u.path == '/events':
            n = int((q.get('limit') or ['100'])[0])
            self._send(200, tail_records(EVENTS_PATH, n))
            return
        if u.path == '/results':
            n = int((q.get('limit') or ['50'])[0])
            self._send(200, tail_records(RESULTS_PATH, n))
            return
        if u.path == '/crashes':
            n = int((q.get('limit') or ['50'])[0])
            self._send(200, tail_records(CRASHES_PATH, n))
            return
        self._send(404, {'error': 'not found'})

    def do_POST(self):
        global LAST_SEEN, EVENT_COUNT, CRASH_COUNT, NEXT_CMD_ID
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if not self._auth(q):
            self._send(403, {'error': 'forbidden'}); return
        body = self._read_body().decode('utf-8', errors='replace')
        if u.path == '/probe':
            now = time.time()
            parts = [p.strip() for p in body.splitlines() if p.strip()]
            if not parts:
                self._send(200, {'ok': True}); return
            append_records(EVENTS_PATH, parts)
            append_records(EVENTS_WRAP_PATH, [
                json.dumps({'srv_ts': now, 'raw': part}, ensure_ascii=False) for part in parts
            ])
            with FILE_LOCK:
                EVENT_COUNT += len(parts)
            LAST_SEEN = now
            self._send(200, {'ok': True, 'accepted': len(parts)})
            return
        if u.path == '/crash':
            now = time.time()
            record = {
                'ts': now,
                'time': time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(now)),
                'body': body,
            }
            append_records(CRASHES_PATH, [json.dumps(record, ensure_ascii=False)])
            append_records(EVENTS_WRAP_PATH, [json.dumps({
                'srv_ts': now, 'event': 'crash_received', 'len': len(body)
            }, ensure_ascii=False)])
            with FILE_LOCK:
                CRASH_COUNT += 1
            LAST_SEEN = now
            self._send(200, {'ok': True})
            return
        if u.path == '/result':
            try:
                obj = json.loads(body)
            except Exception:
                obj = {'raw': body}
            with LOCK:
                RESULTS[str(obj.get('id'))] = obj
            append_records(RESULTS_PATH, [json.dumps(obj, ensure_ascii=False)])
            LAST_SEEN = time.time()
            self._send(200, {'ok': True})
            return
        if u.path == '/command':
            try:
                obj = json.loads(body)
            except Exception as e:
                self._send(400, {'error': f'bad json: {e}'}); return
            cmd = obj.get('cmd')
            if not cmd:
                self._send(400, {'error': 'cmd required'}); return
            with LOCK:
                cid = NEXT_CMD_ID
                NEXT_CMD_ID += 1
                CMD_Q.append({'id': cid, 'cmd': cmd, 'args': obj.get('args') or {}, 'ts': time.time()})
                LOCK.notify_all()
            self._send(200, {'ok': True, 'id': cid})
            return
        self._send(404, {'error': 'not found'})


if __name__ == '__main__':
    # Адрес привязки задаётся при развёртывании (обычно Tailscale IP нового VPS).
    # По умолчанию слушаем только localhost, чтобы случайно не открыть порт в интернет.
    host = os.environ.get('HRWD_BIND', '127.0.0.1')
    port = int(os.environ.get('HRWD_PORT', '8787'))
    srv = ThreadingHTTPServer((host, port), Handler)
    print(f'hrwd probe server on {host}:{port} (max_records={MAX_RECORDS})', flush=True)
    srv.serve_forever()
