import asyncio
import base64
import hashlib
import json
import os
import secrets
import socket
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import httpx
import httpx2
import websockets
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client
from relay.state import State


class MigrationTest(unittest.TestCase):
    def test_legacy_token_migrates_with_backup(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'state.db'
            token = secrets.token_hex(32)
            with sqlite3.connect(path) as db:
                db.execute('CREATE TABLE pairing (digest TEXT PRIMARY KEY, expires REAL NOT NULL)')
                db.execute('CREATE TABLE device (id INTEGER PRIMARY KEY CHECK(id=1), digest TEXT NOT NULL, created REAL NOT NULL)')
                db.execute('INSERT INTO device VALUES (1,?,?)', (hashlib.sha256(token.encode()).hexdigest(), 123.0))
                old_code = 'ABCDEFGHJKLMNPQRSTUV'
                db.execute('INSERT INTO pairing VALUES (?,?)', (hashlib.sha256(old_code.encode()).hexdigest(), 9999999999.0))
            path.chmod(0o600)
            state = State(directory)
            device_id = state.resolve(token)
            self.assertIsNotNone(device_id)
            self.assertEqual(len(device_id), 32)
            self.assertEqual(state.devices()[0]['name'], '기존 기기')
            self.assertEqual(State(directory).resolve(token), device_id)
            backup = list(Path(directory).glob('state.pre-multidevice-*.db'))
            self.assertEqual(len(backup), 1)
            self.assertEqual(backup[0].stat().st_mode & 0o777, 0o600)
            with sqlite3.connect(backup[0]) as db:
                self.assertEqual(db.execute('SELECT id FROM device').fetchone()[0], 1)
            inherited = state.pair(old_code)
            self.assertIsNotNone(inherited)
            self.assertEqual(state.resolve(token), device_id)
            code = state.issue('두 번째')
            second = state.pair(code)
            self.assertIsNotNone(second)
            self.assertEqual(state.resolve(token), device_id)
            self.assertNotEqual(state.resolve(second), device_id)
            self.assertIsNone(state.pair(code))

    def test_job_records_are_device_scoped_and_restart_marks_pending_unknown(self):
        with tempfile.TemporaryDirectory() as directory:
            state = State(directory)
            one = 'a' * 32; two = 'b' * 32
            job = state.begin_job(one, 'operation-1', 'request-1', 'fingerprint')
            self.assertIsNone(job)
            self.assertEqual(state.begin_job(one, 'operation-1', 'request-2', 'fingerprint')['status'], 'pending')
            self.assertIsNone(state.get_job(two, 'operation-1'))
            state.finish_job(one, 'operation-1', 'completed', 'applied', '{"created_count":1}')
            same = state.begin_job(one, 'operation-1', 'request-3', 'fingerprint')
            self.assertEqual(same['result_json'], '{"created_count":1}')
            state.begin_job(two, 'operation-1', 'request-4', 'other-fingerprint')
            restarted = State(directory)
            self.assertEqual(restarted.get_job(two, 'operation-1')['status'], 'unknown')
            self.assertEqual(restarted.get_job(two, 'operation-1')['outcome'], 'unknown')

    def test_job_retention_is_bounded_to_32_per_device(self):
        with tempfile.TemporaryDirectory() as directory:
            state = State(directory)
            for i in range(40):
                state.begin_job('c' * 32, f'op-{i}', f'req-{i}', str(i))
            with sqlite3.connect(state.path) as db:
                self.assertEqual(db.execute('SELECT COUNT(*) FROM jobs WHERE device_id=?', ('c' * 32,)).fetchone()[0], 32)


class MultiDeviceTest(unittest.IsolatedAsyncioTestCase):
    async def test_routing_isolation_and_revoke(self):
        with socket.socket() as sock:
            self.assertNotEqual(sock.connect_ex(('127.0.0.1', 18777)), 0)
        with tempfile.TemporaryDirectory() as directory:
            secret = secrets.token_hex(32)
            env = dict(os.environ, BLENDER_MCP_CLIENT_TOKEN=secret, BLENDER_MCP_STATE_DIR=directory)
            def admin(*args):
                return subprocess.check_output([sys.executable, 'relay/admin.py', *args], env=env, text=True).strip()
            proc = subprocess.Popen([sys.executable, 'relay/server.py'], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                async with httpx.AsyncClient() as http:
                    for _ in range(100):
                        try:
                            await http.get('http://127.0.0.1:18777/mcp'); break
                        except httpx.ConnectError: await asyncio.sleep(.1)
                    else: self.fail('server did not start')
                    tokens = []
                    for name in ('first', 'second'):
                        code = admin('issue', '--name', name)
                        response = await http.post('http://127.0.0.1:18777/pair', json={'code': code})
                        self.assertEqual(response.status_code, 200)
                        tokens.append(response.json()['token'])
                    ids = {item['name']:item['id'] for item in json.loads(admin('list'))}
                    async with websockets.connect('ws://127.0.0.1:18777/ws', additional_headers={'Authorization':'Bearer '+tokens[0]}) as first, \
                               websockets.connect('ws://127.0.0.1:18777/ws', additional_headers={'Authorization':'Bearer '+tokens[1]}) as second, \
                               httpx2.AsyncClient(headers={'X-Blender-Relay-Auth':secret}) as client, \
                               streamable_http_client('http://127.0.0.1:18777/mcp', http_client=client) as (reader, writer), \
                               ClientSession(reader, writer) as session:
                        await session.initialize()
                        async def caps(action, params=None):
                            return await session.call_tool('get_capabilities', {'request': {'action':action, 'params': params or {}}})
                        listed = await caps('list_devices')
                        self.assertEqual(len(listed.structured_content['result']['devices']), 2)
                        self.assertTrue(all(d['connected'] for d in listed.structured_content['result']['devices']))
                        ambiguous = await session.call_tool('query_scene', {})
                        self.assertTrue(ambiguous.is_error)
                        self.assertEqual(ambiguous.structured_content['error']['code'], 'device_selection_required')
                        await caps('select_device', {'device_id':ids['first']})
                        jpeg = bytes.fromhex('ffd8ffc0000b080002000201011100ffd9')
                        capture_task = asyncio.create_task(session.call_tool('capture_viewport', {}))
                        cap_request = json.loads(await asyncio.wait_for(first.recv(), 5))
                        self.assertEqual(cap_request['command'], 'capture_viewport')
                        fake = {'id':cap_request['id'], 'kind':'capture_chunk', 'seq':0, 'data':base64.b64encode(b'wrong').decode()}
                        await second.send(json.dumps(fake))
                        await first.send(json.dumps({'id':cap_request['id'], 'kind':'capture_chunk', 'seq':0, 'data':base64.b64encode(jpeg).decode()}))
                        await first.send(json.dumps({'id':cap_request['id'], 'ok':True, 'result':{'mime':'image/jpeg','chunks':1,'size':len(jpeg),'sha256':hashlib.sha256(jpeg).hexdigest()}}))
                        image = await asyncio.wait_for(capture_task, 5)
                        self.assertFalse(image.is_error)
                        self.assertEqual(base64.b64decode(image.content[0].data), jpeg)
                        task = asyncio.create_task(session.call_tool('get_scene', {}))
                        request = json.loads(await asyncio.wait_for(first.recv(), 5))
                        await second.send(json.dumps({'id':request['id'], 'ok':True, 'scene':{'source':'wrong'}}))
                        with self.assertRaises(asyncio.TimeoutError):
                            await asyncio.wait_for(asyncio.shield(task), .2)
                        await caps('select_device', {'device_id':ids['second']})
                        second_task = asyncio.create_task(session.call_tool('get_scene', {}))
                        second_request = json.loads(await asyncio.wait_for(second.recv(), 5))
                        await first.send(json.dumps({'id':second_request['id'], 'ok':True, 'scene':{'source':'wrong'}}))
                        await first.send(json.dumps({'id':request['id'], 'ok':True, 'scene':{'source':'first'}}))
                        await second.send(json.dumps({'id':second_request['id'], 'ok':True, 'scene':{'source':'second'}}))
                        self.assertEqual(json.loads((await asyncio.wait_for(task, 5)).content[0].text)['source'], 'first')
                        self.assertEqual(json.loads((await asyncio.wait_for(second_task, 5)).content[0].text)['source'], 'second')
                        await second.close(); await second.wait_closed()
                        for _ in range(30):
                            listed = await caps('list_devices')
                            if not next(d for d in listed.structured_content['result']['devices'] if d['id'] == ids['second'])['connected']: break
                            await asyncio.sleep(.1)
                        offline = await caps('select_device', {'device_id':ids['second']})
                        self.assertTrue(offline.is_error)
                        self.assertEqual(offline.structured_content['error']['code'], 'device_offline')
                        denied = await session.call_tool('query_scene', {})
                        self.assertEqual(denied.structured_content['error']['code'], 'device_offline')
                        admin('revoke', ids['second'])
                        denied = await session.call_tool('query_scene', {})
                        self.assertTrue(denied.is_error)
                        self.assertEqual(denied.structured_content['error']['code'], 'selected_device_revoked')
                        self.assertFalse(first.state.name == 'CLOSED')
                        self.assertEqual(len(json.loads(admin('list'))), 1)
            finally:
                proc.terminate()
                try: proc.wait(timeout=5)
                except subprocess.TimeoutExpired: proc.kill(); proc.wait()
