"""Private device registry; token digests never leave this module."""
import hashlib
import fcntl
import os
import secrets
import sqlite3
import stat
import time
from pathlib import Path


def digest(value):
    return hashlib.sha256(value.encode('ascii')).hexdigest()

class State:
    def __init__(self, directory):
        path = Path(directory)
        path.mkdir(mode=0o700, parents=True, exist_ok=True)
        st = path.lstat()
        if not stat.S_ISDIR(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
            raise RuntimeError('State directory must be private and owned by this user')
        self.path = path / 'state.db'
        fd = os.open(self.path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        try:
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
                raise RuntimeError('State DB must be private and owned by this user')
        finally:
            os.close(fd)
        self.initialize()

    def db(self):
        return sqlite3.connect(self.path, timeout=5)

    def initialize(self):
        lock = os.open(self.path.with_name('schema.lock'), os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        try:
            st = os.fstat(lock)
            if not stat.S_ISREG(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
                raise RuntimeError('State lock must be private and owned by this user')
            fcntl.flock(lock, fcntl.LOCK_EX)
            self._initialize()
        finally:
            os.close(lock)

    def _initialize(self):
        with self.db() as db:
            columns = db.execute('PRAGMA table_info(device)').fetchall()
            old = bool(columns) and columns[0][2].upper() == 'INTEGER'
            if old:
                backup = self.path.with_name('state.pre-multidevice-' + secrets.token_hex(8) + '.db')
                fd = os.open(backup, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
                os.close(fd)
                with sqlite3.connect(backup) as dest:
                    db.backup(dest)
            db.execute('BEGIN IMMEDIATE')
            if old:
                db.execute('ALTER TABLE device RENAME TO device_legacy')
            db.execute('CREATE TABLE IF NOT EXISTS pairing (digest TEXT PRIMARY KEY, expires REAL NOT NULL, name TEXT)')
            pairing_columns = {row[1] for row in db.execute('PRAGMA table_info(pairing)')}
            if 'name' not in pairing_columns:
                db.execute('ALTER TABLE pairing ADD COLUMN name TEXT')
            db.execute('CREATE TABLE IF NOT EXISTS device (id TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT NOT NULL UNIQUE, created REAL NOT NULL)')
            if old:
                for token_digest, created in db.execute('SELECT digest,created FROM device_legacy').fetchall():
                    device_id = secrets.token_hex(16)
                    db.execute('INSERT INTO device VALUES (?,?,?,?)', (device_id, '기존 기기', token_digest, created))
                db.execute('DROP TABLE device_legacy')
            db.execute('''CREATE TABLE IF NOT EXISTS jobs (
                device_id TEXT NOT NULL, operation_id TEXT NOT NULL, request_id TEXT NOT NULL,
                fingerprint TEXT NOT NULL, status TEXT NOT NULL, outcome TEXT NOT NULL,
                started REAL NOT NULL, updated REAL NOT NULL, result_json TEXT, error_json TEXT,
                PRIMARY KEY(device_id, operation_id))''')
            # A relay restart cannot know whether an app applied an in-flight edit before its reply was lost.
            db.execute("UPDATE jobs SET status='unknown',outcome='unknown',updated=?,error_json=? WHERE status='pending'",
                       (time.time(), '{"code":"relay_restart_outcome_unknown"}'))
            db.execute("DELETE FROM jobs WHERE updated < ?", (time.time() - 7 * 86400,))

    def begin_job(self, device_id, operation_id, request_id, fingerprint):
        now = time.time()
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            db.execute("DELETE FROM jobs WHERE updated < ?", (now - 7 * 86400,))
            row = db.execute('SELECT device_id,operation_id,request_id,fingerprint,status,outcome,started,updated,result_json,error_json FROM jobs WHERE device_id=? AND operation_id=?',
                             (device_id, operation_id)).fetchone()
            if row:
                return dict(zip(('device_id','operation_id','request_id','fingerprint','status','outcome','started','updated','result_json','error_json'), row))
            db.execute('DELETE FROM jobs WHERE device_id=? AND rowid IN (SELECT rowid FROM jobs WHERE device_id=? ORDER BY updated DESC LIMIT -1 OFFSET 31)',
                       (device_id, device_id))
            db.execute('INSERT INTO jobs VALUES (?,?,?,?,?,?,?,?,NULL,NULL)',
                       (device_id, operation_id, request_id, fingerprint, 'pending', 'unknown', now, now))
        return None

    def finish_job(self, device_id, operation_id, status, outcome, result_json=None, error_json=None):
        if status not in ('completed', 'failed', 'unknown') or outcome not in ('applied', 'not_applied', 'unknown'):
            raise ValueError('Invalid job state')
        if result_json is not None and len(result_json.encode('utf-8')) > 16384:
            result_json = None; status = 'unknown'; outcome = 'unknown'
            error_json = '{"code":"job_result_too_large"}'
        with self.db() as db:
            db.execute('UPDATE jobs SET status=?,outcome=?,updated=?,result_json=?,error_json=? WHERE device_id=? AND operation_id=?',
                       (status, outcome, time.time(), result_json, error_json, device_id, operation_id))

    def get_job(self, device_id, operation_id):
        with self.db() as db:
            row = db.execute('SELECT device_id,operation_id,request_id,status,outcome,started,updated,result_json,error_json FROM jobs WHERE device_id=? AND operation_id=?',
                             (device_id, operation_id)).fetchone()
            if not row:
                return None
            return dict(zip(('device_id','operation_id','request_id','status','outcome','started','updated','result_json','error_json'), row))

    def issue(self, name=None):
        if name is not None:
            name = name.strip()
            if not 1 <= len(name) <= 60 or any(ord(c) < 32 or ord(c) == 127 for c in name):
                raise ValueError('Invalid device name')
        alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
        code = ''.join(secrets.choice(alphabet) for _ in range(20))
        with self.db() as db:
            db.execute('DELETE FROM pairing')
            db.execute('INSERT INTO pairing (digest,expires,name) VALUES (?,?,?)', (digest(code), time.time()+300, name))
        return code

    def pair(self, code):
        if not isinstance(code, str) or len(code) != 20 or not code.isascii() or not code.isalnum():
            return None
        now = time.time()
        token = secrets.token_hex(32)
        device_id = secrets.token_hex(16)
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            row = db.execute('SELECT expires,name FROM pairing WHERE digest=?', (digest(code),)).fetchone()
            if not row or row[0] <= now or db.execute('SELECT COUNT(*) FROM device').fetchone()[0] >= 16:
                return None
            db.execute('DELETE FROM pairing WHERE digest=?', (digest(code),))
            db.execute('INSERT INTO device VALUES (?,?,?,?)', (device_id, row[1] or '기기 ' + device_id[:6], digest(token), now))
        return token

    def resolve(self, token):
        if not isinstance(token, str) or len(token) != 64 or any(c not in '0123456789abcdef' for c in token):
            return None
        with self.db() as db:
            row = db.execute('SELECT id FROM device WHERE digest=?', (digest(token),)).fetchone()
            return row[0] if row else None

    def authorized(self, token):
        return self.resolve(token) is not None

    def devices(self):
        with self.db() as db:
            return [{'id': row[0], 'name': row[1], 'created': row[2]} for row in db.execute('SELECT id,name,created FROM device ORDER BY created,id')]

    def revoke(self, device_id):
        with self.db() as db:
            return db.execute('DELETE FROM device WHERE id=?', (device_id,)).rowcount == 1

    def exists(self):
        with self.db() as db:
            return db.execute('SELECT created FROM device LIMIT 1').fetchone()
