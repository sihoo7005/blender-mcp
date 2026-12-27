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
import time
import unittest
import httpx
import jsonschema
import httpx2
import websockets
from websockets.exceptions import InvalidStatus
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def test_pair_and_round_trip(self):
        with socket.socket() as s:
            self.assertNotEqual(s.connect_ex(('127.0.0.1', 18777)), 0, 'test port in use')
        with tempfile.TemporaryDirectory() as directory:
            client_token = secrets.token_hex(32)
            env = dict(os.environ, BLENDER_MCP_CLIENT_TOKEN=client_token, BLENDER_MCP_STATE_DIR=directory)
            def admin(*action):
                return subprocess.check_output([sys.executable, 'relay/admin.py', *action], env=env, text=True).strip()
            expired = admin('issue')
            with sqlite3.connect(directory + '/state.db') as db: db.execute('UPDATE pairing SET expires=0')
            proc = subprocess.Popen([sys.executable, 'relay/server.py'], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                async with httpx.AsyncClient() as http:
                    for _ in range(100):
                        try: response = await http.get('http://127.0.0.1:18777/mcp'); break
                        except httpx.ConnectError: await asyncio.sleep(.1)
                    else: self.fail('server did not start')
                    self.assertEqual(response.status_code, 401)
                    self.assertEqual((await http.get('http://127.0.0.1:18777/mcp', headers={'X-Blender-Relay-Auth':'incorrect'})).status_code, 401)
                    self.assertEqual((await http.post('http://127.0.0.1:18777/pair', json={'code': expired})).status_code, 401)
                    self.assertEqual((await http.post('http://127.0.0.1:18777/pair', json={'code': 'INVALID'})).status_code, 401)
                    with self.assertRaises(InvalidStatus):
                        async with websockets.connect('ws://127.0.0.1:18777/ws'): pass
                    code = admin('issue')
                    response = await http.post('http://127.0.0.1:18777/pair', json={'code': code})
                    self.assertEqual(response.status_code, 200)
                    token = response.json()['token']
                    device_id = json.loads(admin('list'))[0]['id']
                    self.assertEqual(len(token), 64)
                    self.assertEqual((await http.post('http://127.0.0.1:18777/pair', json={'code':code})).status_code, 401)
                    with sqlite3.connect(directory + '/state.db') as db:
                        self.assertEqual(db.execute('SELECT digest FROM device').fetchone()[0], hashlib.sha256(token.encode()).hexdigest())
                    self.assertEqual(os.stat(directory + '/state.db').st_mode & 0o777, 0o600)
                    self.assertEqual(admin('status'), 'registered')
                    async with websockets.connect('ws://127.0.0.1:18777/ws', additional_headers={'Authorization':'Bearer '+token}) as device:
                        with self.assertRaises(InvalidStatus) as duplicate:
                            async with websockets.connect('ws://127.0.0.1:18777/ws', additional_headers={'Authorization':'Bearer '+token}): pass
                        self.assertEqual(409,duplicate.exception.response.status_code)
                        async with httpx2.AsyncClient(headers={'X-Blender-Relay-Auth':client_token}) as client, streamable_http_client('http://127.0.0.1:18777/mcp', http_client=client) as (reader,writer):
                            async with ClientSession(reader,writer) as session:
                                await session.initialize()
                                tools = (await session.list_tools()).tools
                                legacy = {'get_scene', 'create_object', 'set_transform', 'delete_object'}
                                generic = {'get_capabilities', 'execute_scripts', 'query_scene', 'query_scripts',
                                           'capture_viewport', 'render', 'import_asset', 'export_asset',
                                           'manage_history', 'manage_job', 'get_diagnostics'}
                                self.assertEqual({tool.name for tool in tools}, legacy | generic)
                                by_name = {tool.name: tool for tool in tools}
                                for tool in tools:
                                    jsonschema.Draft202012Validator.check_schema(tool.input_schema)
                                    self.assertEqual(tool.input_schema['type'], 'object')
                                    if tool.name in generic:
                                        self.assertIn('request', tool.input_schema.get('properties', {}))
                                        jsonschema.validate({'request': {'action': 'summary', 'params': {}}}, tool.input_schema)
                                for name, expected in [('get_scene', set()), ('create_object', {'primitive'}),
                                                       ('set_transform', {'object_id', 'position', 'rotation', 'scale'}),
                                                       ('delete_object', {'object_id'})]:
                                    self.assertEqual(set(by_name[name].input_schema.get('required', [])), expected)
                                sample = {'version': 1, 'objects': [
                                    {'id': 'a', 'primitive': 'CUBE'}, {'id': 'b', 'primitive': 'SPHERE'}]}
                                async def roundtrip(name, args, expected, payload=None, field='scene'):
                                    task = asyncio.create_task(session.call_tool(name, args))
                                    req = json.loads(await asyncio.wait_for(device.recv(), 5))
                                    if name == 'query_scene' and expected == 'get_scene':
                                        self.assertEqual(req['command'], 'query_scene')
                                        await device.send(json.dumps({'id': req['id'], 'ok': False, 'error': 'invalid_command'}))
                                        req = json.loads(await asyncio.wait_for(device.recv(), 5))
                                    self.assertEqual(req['command'], expected)
                                    await device.send(json.dumps({'id': req['id'], 'ok': True, field: sample if payload is None else payload}))
                                    return await asyncio.wait_for(task, 5)
                                for name, args in [
                                    ('get_scene', {}), ('create_object', {'primitive': 'CUBE'}),
                                    ('set_transform', {'object_id': 'a', 'position': [0, 0, 0], 'rotation': [0, 0, 0], 'scale': [1, 1, 1]}),
                                    ('delete_object', {'object_id': 'a'})]:
                                    response = await roundtrip(name, args, name)
                                    self.assertFalse(response.is_error)
                                    self.assertEqual(json.loads(response.content[0].text), sample)
                                for tool,action,params in [("query_scene","timeline",{}),("execute_scripts","timeline_edit",{"op":"seek","ms":1250}),("execute_scripts","timeline_edit",{"op":"physics","object_id":"abc","enabled":True,"force_n":[1,2,3]})]:
                                    payload={"ms":1250,"playing":False}
                                    res=await roundtrip(tool,{"request":{"action":action,"params":params}},action,payload,"result")
                                    self.assertEqual(res.structured_content["result"],payload)
                                for bad in [{"op":"physics","object_id":"abc","enabled":True,"force_n":[1,2]},{"op":"physics","object_id":"abc","enabled":False,"velocity_m_s":[1,2,3]},{"op":"seek","ms":-1},{"op":"configure","hz":0},{"op":"key","ms":0,"object_id":"abc","scale":[1,0,1]}]:
                                    res=await session.call_tool("execute_scripts",{"request":{"action":"timeline_edit","params":bad}})
                                    self.assertTrue(res.is_error)
                                summary = await roundtrip('query_scene', {}, 'get_scene')
                                self.assertFalse(summary.is_error)
                                self.assertEqual(summary.structured_content['result']['object_count'], 2)
                                direct = await roundtrip('query_scene', {'request': {'action':'list', 'params':{'offset':0}, 'limit':1}}, 'query_scene', {'scene_version':1,'total':292,'objects':[{'id':'a'}],'next_offset':1,'scene_revision':None}, 'result')
                                self.assertEqual(direct.structured_content['result']['next_offset'], 1)
                                scoped_task = asyncio.create_task(session.call_tool('execute_scripts', {'request':{'action':'run','params':{'code':'model.setVisible("a",false)','target_ids':['a','b']}}}))
                                scoped = json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(scoped['params']['target_ids'], ['a','b'])
                                await device.send(json.dumps({'id':scoped['id'],'ok':False,'error':{'code':'snapshot_too_large','details':{'stage':'snapshot','current':292,'maximum':256,'unit':'objects'}}}))
                                limited = await asyncio.wait_for(scoped_task,5)
                                self.assertEqual(limited.structured_content['error']['code'],'snapshot_too_large')
                                self.assertEqual(limited.structured_content['error']['details']['current'],292)
                                self.assertIn('target_ids', limited.structured_content['error']['message'])
                                empty_task = asyncio.create_task(session.call_tool('execute_scripts', {'request':{'params':{'code':'model.output(model.list().length)','target_ids':[]}}}))
                                empty_req = json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(empty_req['params']['target_ids'],[])
                                await device.send(json.dumps({'id':empty_req['id'],'ok':True,'result':{'created_ids':[],'created_count':0,'output':0}}))
                                self.assertFalse((await empty_task).is_error)
                                fields_page = await roundtrip('query_scene', {'request':{'action':'list','params':{'offset':0,'fields':['id']},'limit':1}}, 'query_scene', {'scene_version':1,'total':292,'objects':[{'id':'a','name':'part','position':[0,0,0]}],'next_offset':1,'scene_revision':None}, 'result')
                                self.assertEqual(fields_page.structured_content['result']['objects'],[{'id':'a'}])
                                long_code = '/*' + '가' * 5000 + 'x' * (16384 - len(('/*' + '가' * 5000 + '*/model.output(42);').encode('utf-8'))) + '*/model.output(42);'
                                self.assertEqual(len(long_code.encode('utf-8')),16384)
                                request = {'request': {'action':'run','operation_id':'long-script-once','params':{'code':long_code}}}
                                task = asyncio.create_task(session.call_tool('execute_scripts', request))
                                probe = json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(probe['command'],'script_capabilities')
                                await device.send(json.dumps({'id':probe['id'],'ok':True,'result':{'enabled':True,'language':'javascript','code_bytes':16384,'script_upload_version':1}}))
                                parts = []
                                while True:
                                    frame = json.loads(await asyncio.wait_for(device.recv(),5))
                                    self.assertLessEqual(len(json.dumps(frame,ensure_ascii=False).encode()),32768)
                                    if frame.get('kind') != 'script_upload_chunk': break
                                    self.assertEqual(frame['seq'],len(parts))
                                    parts.append(base64.b64decode(frame['data'],validate=True))
                                payload = b''.join(parts)
                                self.assertEqual(frame['params']['chunks'],len(parts))
                                self.assertEqual(frame['params']['sha256'],hashlib.sha256(payload).hexdigest())
                                self.assertEqual(json.loads(payload)['code'],long_code)
                                await device.send(json.dumps({'id':frame['id'],'ok':True,'result':{'created_ids':[],'created_count':0,'output':42}}))
                                self.assertFalse((await asyncio.wait_for(task,5)).is_error)
                                repeated=await session.call_tool('execute_scripts',request)
                                self.assertFalse(repeated.is_error)
                                with self.assertRaises(asyncio.TimeoutError): await asyncio.wait_for(device.recv(),.2)
                                old_task = asyncio.create_task(session.call_tool('execute_scripts', {'request': {'action':'run','operation_id':'old-device-large','params':{'code':long_code}}}))
                                probe = json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(probe['command'],'script_capabilities')
                                await device.send(json.dumps({'id':probe['id'],'ok':True,'result':{'enabled':True,'language':'javascript','code_bytes':8192}}))
                                old_result = await asyncio.wait_for(old_task,5)
                                self.assertEqual(old_result.structured_content['error']['code'],'script_upload_unavailable')
                                with self.assertRaises(asyncio.TimeoutError): await asyncio.wait_for(device.recv(),.2)
                                page = await roundtrip('query_scene', {'request': {'action': 'list', 'params': {'primitive': 'CUBE'}, 'limit': 1}}, 'get_scene')
                                self.assertEqual([o['id'] for o in page.structured_content['result']['objects']], ['a'])
                                self.assertIn('warnings', page.structured_content)
                                legacy_page = await roundtrip('query_scene', {'request': {'offset': 1, 'limit': 1}}, 'get_scene')
                                self.assertEqual(legacy_page.structured_content['result']['objects'][0]['id'], 'b')
                                caps = {'enabled': True, 'language': 'javascript', 'api': 'model.mesh', 'api_version': 2, 'code_bytes': 8192, 'capture_viewport': True}
                                for tv in (1,2,3):
                                    result=await roundtrip('get_capabilities',{},'script_capabilities',{**caps,'timeline_version':tv,'viewport_attached':False},'result')
                                    android=result.structured_content['result']['android']
                                    self.assertIs(android['execute_scripts']['timeline']['foreground_only'],tv==1)
                                    self.assertEqual('physics' in android['execute_scripts']['timeline']['operations'],tv==3)
                                    self.assertIs(android['capture_viewport']['viewport_attached'],False)
                                    self.assertIs(android['capture_viewport']['foreground_only'],True)
                                no_view=asyncio.create_task(session.call_tool('capture_viewport',{}))
                                request=json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(request['command'],'capture_viewport')
                                await device.send(json.dumps({'id':request['id'],'ok':False,'error':{'code':'viewport_unavailable'}}))
                                err=await asyncio.wait_for(no_view,5)
                                self.assertEqual(err.structured_content['error']['code'],'viewport_unavailable')
                                capabilities = await roundtrip('get_capabilities', {}, 'script_capabilities', caps, 'result')
                                self.assertFalse(capabilities.is_error)
                                self.assertEqual(capabilities.structured_content['result']['android']['execute_scripts']['status'], 'development_enabled')
                                self.assertEqual(capabilities.structured_content['result']['android']['capture_viewport']['status'], 'supported')
                                self.assertIn('setTransform(id, {position?, rotation?, scale?})', capabilities.structured_content['result']['android']['execute_scripts']['functions'])
                                caps3 = {**caps, 'api_version': 3, 'batch_scripts': True}
                                cap3 = await roundtrip('get_capabilities', {}, 'script_capabilities', caps3, 'result')
                                self.assertEqual(cap3.structured_content['result']['android']['execute_scripts']['batch_scripts'], 'supported')
                                self.assertEqual(cap3.structured_content['result']['android']['execute_scripts']['batch_max_codes'], 4)
                                caps5 = {**caps, 'api_version': 5, 'batch_scripts': True, 'saved_scripts': True, 'update_scripts': True}
                                cap5 = await roundtrip('get_capabilities', {}, 'script_capabilities', caps5, 'result')
                                self.assertEqual(cap5.structured_content['result']['android']['execute_scripts']['saved_script_modes'], ['append', 'update'])
                                caps6 = {**caps5, 'api_version': 6, 'replace_scripts': True, 'delete_scripts': True}
                                cap6 = await roundtrip('get_capabilities', {}, 'script_capabilities', caps6, 'result')
                                self.assertEqual(cap6.structured_content['result']['android']['execute_scripts']['saved_script_modes'], ['append', 'update', 'replace'])
                                self.assertEqual(cap6.structured_content['result']['android']['execute_scripts']['delete_scripts'], 'supported')
                                caps7 = {**caps6, 'api_version': 7, 'materials': True, 'material_fields': 'baseColor[rgba],metallic,roughness,emissive[rgb]',
                                         'diagnostics': {'status':'supported','fps':'unknown'},
                                         'structured_errors': {'status':'supported','message_max_chars':240},
                                         'local_glb_import': {'status':'supported','max_file_bytes':25165824}}
                                cap7 = await roundtrip('get_capabilities', {}, 'script_capabilities', caps7, 'result')
                                functions7 = cap7.structured_content['result']['android']['execute_scripts']['functions']
                                self.assertIn('setMaterial(id, {baseColor:[r,g,b,a], metallic, roughness, emissive:[r,g,b]})', functions7)
                                self.assertEqual(cap7.structured_content['result']['android']['execute_scripts']['saved_script_modes'], ['append', 'update', 'replace'])
                                self.assertEqual(cap7.structured_content['result']['android']['execute_scripts']['local_glb_import']['max_file_bytes'], 25165824)
                                origin_key = "mesh(name, vertices, indices, {origin: 'center' | 'keep'})"
                                self.assertNotIn(origin_key, functions7)
                                origin_cap = await roundtrip('get_capabilities', {}, 'script_capabilities', {**caps7, 'mesh_origin_center': True}, 'result')
                                self.assertIn(origin_key, origin_cap.structured_content['result']['android']['execute_scripts']['functions'])
                                self.assertEqual(origin_cap.structured_content['result']['android']['execute_scripts']['result_bytes'], 65536)
                                big_cap = await roundtrip('get_capabilities', {}, 'script_capabilities', {**caps7, 'result_bytes': 8388608, 'result_chunk_bytes': 65536}, 'result')
                                self.assertEqual(big_cap.structured_content['result']['android']['execute_scripts']['result_bytes'], 8388608)
                                self.assertEqual(big_cap.structured_content['result']['android']['execute_scripts']['result_chunk_bytes'], 65536)
                                bigger_cap = await roundtrip('get_capabilities', {}, 'script_capabilities', {**caps7, 'result_bytes': 16777216, 'result_chunk_bytes': 131072}, 'result')
                                self.assertEqual(bigger_cap.structured_content['result']['android']['execute_scripts']['result_bytes'], 16777216)
                                self.assertEqual(bigger_cap.structured_content['result']['android']['execute_scripts']['result_chunk_bytes'], 131072)
                                new_caps = {**caps7, 'snapshot_upload_version':1, 'snapshot_transport_bytes':16777216, 'snapshot_chunk_bytes':131072, 'snapshot_bytes':2097152, 'snapshot_budget_bytes':1048576, 'snapshot_scope':True, 'snapshot_empty':True, 'snapshot_fields':True}
                                new_cap = await roundtrip('get_capabilities', {}, 'script_capabilities', new_caps, 'result')
                                snap = new_cap.structured_content['result']['android']['execute_scripts']['snapshot']
                                self.assertIsNone(snap['max_objects']); self.assertTrue(snap['empty_target_ids']); self.assertEqual(snap['current_budget_bytes'],1048576)
                                self.assertEqual(bigger_cap.structured_content['result']['android']['execute_scripts']['snapshot']['max_objects'],256)
                                modern_caps = {**new_caps, 'large_run_version':1, 'script_upload_version':2, 'code_bytes':65536, 'script_upload_max_payload_bytes':524288, 'snapshot_transport_bytes':67108864, 'snapshot_bytes':16777216, 'result_bytes':67108864, 'result_chunk_bytes':131072, 'runtime_heap_bytes':100663296, 'result_budget_bytes':33554432, 'packed_geometry':True, 'result_counts':True}
                                modern_cap = await roundtrip('get_capabilities', {}, 'script_capabilities', modern_caps, 'result')
                                info = modern_cap.structured_content['result']['android']['execute_scripts']
                                self.assertEqual(info['geometry_limits']['changes'],4096)
                                self.assertEqual(info['snapshot']['target_ids_max'],4096)
                                self.assertEqual(info['result_bytes'],67108864)
                                self.assertEqual(info['runtime_heap_bytes'],100663296)
                                self.assertEqual(info['batch_max_codes'],16)
                                huge_code='/*'+'x'*(65536-len('/* */model.output(42);'))+' */model.output(42);'
                                targets=['part%04d'%i for i in range(4096)]
                                request={'request':{'action':'run','params':{'code':huge_code,'target_ids':targets,'return_ids':True}}}
                                task=asyncio.create_task(session.call_tool('execute_scripts',request))
                                probe=json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(probe['command'],'script_capabilities')
                                await device.send(json.dumps({'id':probe['id'],'ok':True,'result':modern_caps}))
                                parts=[]
                                while True:
                                    frame=json.loads(await asyncio.wait_for(device.recv(),5))
                                    if frame.get('kind')!='script_upload_chunk': break
                                    self.assertEqual(frame['seq'],len(parts)); parts.append(base64.b64decode(frame['data'],validate=True))
                                decoded=b''.join(parts)
                                self.assertGreater(len(parts),3)
                                self.assertEqual(json.loads(decoded),request['request']['params'])
                                self.assertEqual(frame['params']['sha256'],hashlib.sha256(decoded).hexdigest())
                                response={'created_ids':[], 'created_count':0, 'created_ids_truncated':False, 'updated_count':4096, 'deleted_count':0,'updated_ids':targets[:16],'updated_ids_truncated':True,'deleted_ids':[],'deleted_ids_truncated':False,'output':42}
                                await device.send(json.dumps({'id':frame['id'],'ok':True,'result':response}))
                                self.assertEqual((await task).structured_content['result']['updated_count'],4096)
                                modern_batch={'created_ids':['id%d'%i for i in range(16)],'created_count':512,'created_ids_truncated':True,'updated_count':0,'deleted_count':0,'output':[{'index':0,'created_ids':['id%d'%i for i in range(16)],'created_count':256,'output':1},{'index':1,'created_ids':[],'created_count':256,'output':2}]}
                                modern_result=await roundtrip('execute_scripts',{'request':{'params':{'codes':['1;','2;']}}},'execute_scripts',modern_batch,'result')
                                self.assertFalse(modern_result.is_error)
                                self.assertEqual(modern_result.structured_content['result']['created_count'],512)
                                limit_task=asyncio.create_task(session.call_tool('execute_scripts',{'request':{'params':{'code':'1;'}}}))
                                cmd=json.loads(await asyncio.wait_for(device.recv(),5))
                                detail={'stage':'runtime','limit':'change_limit','current':4097,'maximum':4096,'unit':'changes','function':'setMaterial','script_index':0}
                                await device.send(json.dumps({'id':cmd['id'],'ok':False,'error':{'code':'change_limit','details':detail}}))
                                error=(await limit_task).structured_content['error']
                                self.assertEqual(error['code'],'change_limit'); self.assertEqual(error['details'],detail)

                                oversized = asyncio.create_task(session.call_tool('execute_scripts', {'request': {'params': {'code':'1;'}}}))
                                cmd = json.loads(await asyncio.wait_for(device.recv(),5))
                                detail = {'stage':'result','current':16777217,'maximum':16777216,'unit':'bytes'}
                                await device.send(json.dumps({'id':cmd['id'],'ok':False,'error':{'code':'invalid_result','details':detail}}))
                                self.assertEqual((await oversized).structured_content['error']['details'],detail)

                                detail = await session.call_tool('get_capabilities', {'request': {'action': 'function', 'params': {'name': 'render'}}})
                                self.assertEqual(detail.structured_content['result']['default_action'], 'start')
                                domain = await roundtrip('get_capabilities', {'request': {'action': 'domain', 'params': {'domain': 'android'}}}, 'script_capabilities', caps, 'result')
                                self.assertEqual(domain.structured_content['result']['android']['execute_scripts']['status'], 'development_enabled')
                                diagnostic_task = asyncio.create_task(session.call_tool('get_diagnostics', {}))
                                diagnostic_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                self.assertEqual(diagnostic_request['command'], 'diagnostics')
                                await device.send(json.dumps({'id':diagnostic_request['id'],'ok':True,'result':{'status':'measured'}}))
                                diagnostic = await asyncio.wait_for(diagnostic_task, 5)
                                self.assertTrue(diagnostic.structured_content['result']['relay']['device_connected'])
                                defaults = {'render': 'start', 'import_asset': 'import', 'export_asset': 'export',
                                            'manage_history': 'undo', 'manage_job': 'get'}
                                for name in generic - {'get_capabilities', 'query_scene', 'get_diagnostics', 'execute_scripts', 'capture_viewport', 'query_scripts', 'manage_job'}:
                                    res = await session.call_tool(name, {})
                                    self.assertTrue(res.is_error, name)
                                    self.assertEqual(res.structured_content['error']['code'], 'unsupported')
                                    self.assertIn(f'{name}.{defaults[name]}', res.structured_content['error']['message'])
                                    self.assertEqual(json.loads(res.content[0].text), res.structured_content)
                                run_request = {'request': {'action': 'run', 'params': {'code': "model.mesh('a',[],[])"}, 'operation_id':'job-result-1'}}
                                run = await roundtrip('execute_scripts', run_request,
                                                      'execute_scripts', {'created_ids': ['abc-123'], 'created_count': 1}, 'result')
                                self.assertFalse(run.is_error)
                                self.assertEqual(run.structured_content['result']['created_ids'], ['abc-123'])
                                self.assertEqual(run.structured_content['result']['operation_id'], 'job-result-1')
                                job = await session.call_tool('manage_job', {'request': {'action':'get','params':{'operation_id':'job-result-1','device_id':device_id}}})
                                self.assertEqual(job.structured_content['result']['status'], 'completed')
                                self.assertEqual(job.structured_content['result']['result']['created_ids'], ['abc-123'])
                                repeated = await session.call_tool('execute_scripts', run_request)
                                self.assertFalse(repeated.is_error)
                                self.assertEqual(repeated.structured_content['result'], run.structured_content['result'])
                                with self.assertRaises(asyncio.TimeoutError):
                                    await asyncio.wait_for(device.recv(), .1)
                                conflict = await session.call_tool('execute_scripts', {'request': {'action':'run','params':{'code':'different'},'operation_id':'job-result-1'}})
                                self.assertEqual(conflict.structured_content['error']['code'], 'operation_id_conflict')
                                failure_task = asyncio.create_task(session.call_tool('execute_scripts', {'request': {'action':'run','params':{'code':'throw Error(\"x\")'},'operation_id':'job-error-1'}}))
                                failure_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                details = {'kind':'SyntaxError','message':'Bearer abcdef012345678901234567890123456789','stage':'runtime','script_index':0,'object_index':None,'vertex_index':None,'index_index':None,'line':1,'column':2,'stack_frames':1,'execution_ms':12,'validation_ms':None}
                                await device.send(json.dumps({'id':failure_request['id'],'ok':False,'error':{'code':'script_error','details':details}}))
                                failed = await asyncio.wait_for(failure_task, 5)
                                self.assertTrue(failed.is_error)
                                self.assertEqual(failed.structured_content['error']['details']['stage'], 'runtime')
                                self.assertEqual(failed.structured_content['error']['details']['message'], 'Bearer [redacted]')
                                self.assertEqual(failed.structured_content['error']['details']['execution_ms'], 12)
                                failed_job = await session.call_tool('manage_job', {'request': {'action':'get','params':{'operation_id':'job-error-1','device_id':device_id}}})
                                self.assertEqual(failed_job.structured_content['result']['status'], 'failed')
                                self.assertEqual(failed_job.structured_content['result']['outcome'], 'not_applied')
                                for payload in [
                                    {'created_ids': [], 'created_count': 0, 'output': 11},
                                    {'created_ids': [], 'created_count': 0, 'output': [{'id': 'a', 'name': '큐브'}]},
                                    {'created_ids': [], 'created_count': 0, 'output': None},
                                    {'created_ids': [], 'created_count': 0, 'output': 'x' * 8188},
                                    {'created_ids': ['new-1'], 'created_count': 1, 'output': {'edited': True}},
                                ]:
                                    res = await roundtrip('execute_scripts', {'request': {'params': {'code': '1;'}}}, 'execute_scripts', payload, 'result')
                                    self.assertFalse(res.is_error)
                                    self.assertEqual({k:v for k,v in res.structured_content['result'].items() if k != 'operation_id'}, payload)
                                    self.assertTrue(res.structured_content['result']['operation_id'])
                                for payload in [
                                    {'created_ids': [], 'created_count': 0},
                                    {'created_ids': ['a'], 'created_count': 0, 'output': None},
                                    {'created_ids': ['a', 'a'], 'created_count': 2, 'output': None},
                                    {'created_ids': ['bad/id'], 'created_count': 1, 'output': None},
                                    {'created_ids': [], 'created_count': False, 'output': None},
                                    {'created_ids': [], 'created_count': 0, 'output': 'x' * 8192},
                                    {'created_ids': [], 'created_count': 0, 'output': None, 'extra': 1},
                                ]:
                                    res = await roundtrip('execute_scripts', {'request': {'params': {'code': '1;'}}}, 'execute_scripts', payload, 'result')
                                    self.assertTrue(res.is_error)
                                    self.assertEqual(res.structured_content['error']['code'], 'invalid_device_response')
                                    self.assertEqual(res.structured_content['error']['outcome'], 'unknown')
                                query = await roundtrip('query_scripts', {}, 'query_scripts', {'scripts': [{'id': 's1', 'version': 1, 'runs': 1}], 'offset': 0, 'total': 1}, 'result')
                                self.assertFalse(query.is_error)
                                getscript = await roundtrip('query_scripts', {'request': {'action': 'get', 'params': {'script_id': 's1'}}}, 'query_scripts', {'script': {'id': 's1', 'revisions': [{'version': 1, 'source': '1;'}], 'runs': []}}, 'result')
                                self.assertFalse(getscript.is_error)
                                malformed = await roundtrip('query_scripts', {'request': {'action': 'get', 'params': {'script_id': 's1'}}}, 'query_scripts', {'script': {'id': 'other', 'revisions': [], 'runs': []}}, 'result')
                                self.assertTrue(malformed.is_error)
                                self.assertEqual(malformed.structured_content['error']['code'], 'invalid_device_response')
                                updated = await roundtrip('execute_scripts', {'request': {'action': 'update_source', 'params': {'script_id': 's1', 'expected_version': 1, 'code': '2;'}}}, 'update_script', {'script_id': 's1', 'version': 2}, 'result')
                                self.assertFalse(updated.is_error)
                                save_result = {'created_ids': [], 'created_count': 0, 'script_ids': ['s1'], 'output': [{'index': 0, 'created_ids': [], 'output': None}]}
                                save = await roundtrip('execute_scripts', {'request': {'action': 'save_run', 'params': {'codes': ['1;']}}}, 'save_scripts', save_result, 'result')
                                self.assertFalse(save.is_error)
                                rerun = await roundtrip('execute_scripts', {'request': {'action': 'run_saved', 'params': {'script_id': 's1', 'mode': 'append'}}}, 'run_saved', save_result, 'result')
                                self.assertFalse(rerun.is_error)
                                update_req = {'request': {'action': 'run_saved', 'params': {'script_id': 's1', 'mode': 'update', 'target_ids': ['obj-a']}}}
                                updated_run = await roundtrip('execute_scripts', update_req, 'run_saved', save_result, 'result')
                                self.assertFalse(updated_run.is_error)
                                wrong_updated = {'created_ids': ['x'], 'created_count': 1, 'script_ids': ['s1'], 'output': [{'index': 0, 'created_ids': ['x'], 'output': None}]}
                                self.assertTrue((await roundtrip('execute_scripts', update_req, 'run_saved', wrong_updated, 'result')).is_error)
                                history = {'script': {'id': 's1', 'revisions': [{'version': 1, 'source': '1;'}], 'runs': [{'version': 1, 'created_ids': [], 'mode': 'update', 'target_ids': ['obj-a']}]}}
                                self.assertFalse((await roundtrip('query_scripts', {'request': {'action': 'get', 'params': {'script_id': 's1'}}}, 'query_scripts', history, 'result')).is_error)
                                replace_req = {'request': {'action': 'run_saved', 'params': {'script_id': 's1', 'mode': 'replace'}}}
                                replaced = {'created_ids':['new'], 'created_count':1, 'script_ids':['s1'], 'replaced_ids':['old'], 'output':[{'index':0,'created_ids':['new'],'output':None}]}
                                self.assertFalse((await roundtrip('execute_scripts', replace_req, 'run_saved', replaced, 'result')).is_error)
                                self.assertTrue((await roundtrip('execute_scripts', replace_req, 'run_saved', {**replaced, 'replaced_ids':['new']}, 'result')).is_error)
                                deleted = await roundtrip('execute_scripts', {'request': {'action':'delete_script','params':{'script_id':'s1','expected_version':1}}}, 'delete_script', {'script_id':'s1','deleted':True}, 'result')
                                self.assertFalse(deleted.is_error)
                                self.assertTrue((await roundtrip('execute_scripts', {'request': {'action':'delete_script','params':{'script_id':'s1','expected_version':1}}}, 'delete_script', {'script_id':'s1','deleted':1}, 'result')).is_error)
                                empty_replace = {'created_ids':[], 'created_count':0, 'script_ids':['s1'], 'replaced_ids':['old'], 'output':[{'index':0,'created_ids':[],'output':None}]}
                                self.assertTrue((await roundtrip('execute_scripts', replace_req, 'run_saved', empty_replace, 'result')).is_error)
                                replace_history = {'script': {'id':'s1','revisions':[{'version':1,'source':'1;'}],'runs':[{'version':1,'created_ids':['new'],'mode':'replace','removed_ids':['old']}]}}
                                self.assertFalse((await roundtrip('query_scripts', {'request':{'action':'get','params':{'script_id':'s1'}}}, 'query_scripts', replace_history, 'result')).is_error)
                                batch_payload = {'created_ids': ['new-1'], 'created_count': 1, 'output': [
                                    {'index': 0, 'created_ids': ['new-1'], 'output': None},
                                    {'index': 1, 'created_ids': [], 'output': {'name': 'changed'}}]}
                                batch_request = {'request': {'action': 'run', 'params': {'codes': ['1;', '2;']}}}
                                batch_result = await roundtrip('execute_scripts', batch_request, 'execute_scripts', batch_payload, 'result')
                                self.assertFalse(batch_result.is_error)
                                self.assertEqual({k:v for k,v in batch_result.structured_content['result'].items() if k != 'operation_id'}, batch_payload)
                                wrong_batch = {'created_ids': ['new-1'], 'created_count': 1, 'output': [
                                    {'index': 0, 'created_ids': [], 'output': None},
                                    {'index': 1, 'created_ids': [], 'output': None}]}
                                bad_batch = await roundtrip('execute_scripts', batch_request, 'execute_scripts', wrong_batch, 'result')
                                self.assertTrue(bad_batch.is_error)
                                self.assertEqual(bad_batch.structured_content['error']['code'], 'invalid_device_response')
                                zero_batch = {'created_ids': [], 'created_count': 0, 'output': [
                                    {'index': 0, 'created_ids': [], 'output': 11},
                                    {'index': 1, 'created_ids': [], 'output': None}]}
                                self.assertFalse((await roundtrip('execute_scripts', batch_request, 'execute_scripts', zero_batch, 'result')).is_error)
                                unsupported_task = asyncio.create_task(session.call_tool('execute_scripts', batch_request))
                                old_req = json.loads(await asyncio.wait_for(device.recv(), 5))
                                await device.send(json.dumps({'id': old_req['id'], 'ok': False, 'error': 'invalid_command'}))
                                self.assertEqual((await unsupported_task).structured_content['error']['code'], 'unsupported')
                                blocked_task = asyncio.create_task(session.call_tool('execute_scripts', {'request': {'params': {'code': '1;'}}}))
                                blocked_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                self.assertEqual(blocked_request['command'], 'execute_scripts')
                                await device.send(json.dumps({'id': blocked_request['id'], 'ok': False, 'error': 'scripts_disabled'}))
                                blocked = await asyncio.wait_for(blocked_task, 5)
                                self.assertTrue(blocked.is_error)
                                self.assertEqual(blocked.structured_content['error']['code'], 'scripts_disabled')
                                invalid_script = await session.call_tool('execute_scripts', {'request': {'params': {'code': 'x' * 65537}}})
                                self.assertTrue(invalid_script.is_error)
                                self.assertEqual(invalid_script.structured_content['error']['code'], 'code_too_large')
                                self.assertEqual(invalid_script.structured_content['error']['details'], {'stage':'request','current':65537,'maximum':65536,'unit':'bytes'})
                                jpeg = bytes.fromhex('ffd8ffc0000b080002000201011100ffd9')
                                capture_task = asyncio.create_task(session.call_tool('capture_viewport', {}))
                                cap_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                self.assertEqual(cap_request['command'], 'capture_viewport')
                                await device.send(json.dumps({'id':cap_request['id'], 'kind':'capture_chunk', 'seq':0, 'data':base64.b64encode(jpeg).decode()}))
                                await device.send(json.dumps({'id':cap_request['id'], 'ok':True, 'result':{'mime':'image/jpeg','chunks':1,'size':len(jpeg),'sha256':hashlib.sha256(jpeg).hexdigest()}}))
                                capture = await asyncio.wait_for(capture_task, 5)
                                self.assertFalse(capture.is_error)
                                self.assertEqual(capture.content[0].type, 'image')
                                self.assertEqual(capture.content[0].mime_type, 'image/jpeg')
                                self.assertEqual(base64.b64decode(capture.content[0].data), jpeg)
                                settings = {k:{"configured":d*100,"default":d,"maximum":d*100,"engine":e,"effective":e} for k,(d,e) in {"runtime_heap_mib":(64,128),"vertices":(100000,250000),"indices":(600000,1500000),"meshes":(256,512),"changes":(2048,4096),"snapshot_mib":(8,16),"result_mib":(32,64),"execution_seconds":(15,30),"code_kib":(32,64),"batch":(8,16),"targets":(2048,4096)}.items()}
                                settings['changes']['configured']=100; settings['changes']['effective']=100
                                settings['code_kib']['configured']=32; settings['code_kib']['effective']=32
                                v134={**modern_caps,'app_version':'0.13.4-dev','limit_settings_version':1,'limit_settings':settings,'observation_version':1,'capture_max_dimension':2048,'capture_max_bytes':2097152,'capture_viewport':True}
                                current=await roundtrip('get_capabilities',{},'script_capabilities',v134,'result')
                                android=current.structured_content['result']['android']
                                self.assertEqual(android['execute_scripts']['geometry_limits']['changes'],100)
                                self.assertEqual(android['execute_scripts']['code_bytes'],32768)
                                self.assertEqual(android['execute_scripts']['app_version'],'0.13.4-dev')
                                self.assertEqual(android['capture_viewport']['max_dimension'],2048)
                                task=asyncio.create_task(session.call_tool('capture_viewport',{'request':{'action':'capture_multi','params':{'views':['front','top'],'max_dimension':2048,'target_ids':['a']}}}))
                                probe=json.loads(await asyncio.wait_for(device.recv(),5))
                                self.assertEqual(probe['command'],'script_capabilities')
                                await device.send(json.dumps({'id':probe['id'],'ok':True,'result':v134}))
                                jpeg_large=bytearray(jpeg); jpeg_large[7:9]=(1024).to_bytes(2,'big'); jpeg_large[9:11]=(2048).to_bytes(2,'big')
                                for view in ('front','top'):
                                    req=json.loads(await asyncio.wait_for(device.recv(),5))
                                    self.assertEqual(req['params'],{'view':view,'max_dimension':2048,'target_ids':['a']})
                                    await device.send(json.dumps({'id':req['id'],'kind':'capture_chunk','seq':0,'data':base64.b64encode(jpeg_large).decode()}))
                                    await device.send(json.dumps({'id':req['id'],'ok':True,'result':{'mime':'image/jpeg','chunks':1,'size':len(jpeg_large),'sha256':hashlib.sha256(jpeg_large).hexdigest()}}))
                                response=await asyncio.wait_for(task,5)
                                self.assertFalse(response.is_error)
                                self.assertEqual([c.type for c in response.content],['text','image','text','image'])
                                self.assertEqual(base64.b64decode(response.content[1].data),jpeg_large)
                                bad=await session.call_tool('capture_viewport',{'request':{'params':{'max_dimension':2049}}})
                                self.assertEqual(bad.structured_content['error']['code'],'invalid_request')
                                low_limit=asyncio.create_task(session.call_tool('execute_scripts',{'request':{'params':{'code':'1;'}}}))
                                req=json.loads(await asyncio.wait_for(device.recv(),5))
                                detail={'stage':'runtime','limit':'change_limit','current':101,'maximum':100,'unit':'changes','function':'setMaterial','script_index':0}
                                await device.send(json.dumps({'id':req['id'],'ok':False,'error':{'code':'change_limit','details':detail}}))
                                self.assertEqual((await low_limit).structured_content['error']['details'],detail)
                                v135={**v134,'app_version':'0.13.5-dev','group_api_version':1,'flat_vertices':True,'partial_material':True,'mesh_counts':True}
                                current=await roundtrip('get_capabilities',{},'script_capabilities',v135,'result')
                                info=current.structured_content['result']['android']['execute_scripts']
                                self.assertTrue(info['flat_vertices']); self.assertTrue(info['partial_material'])
                                self.assertIn('group_members',info['groups']['query_actions'])
                                group_result={'total':1,'items':[{'id':'school','name':'학교','parent_id':None,'direct_count':1,'child_count':0}],'next_offset':None}
                                got=await roundtrip('query_scene',{'request':{'action':'groups','params':{},'limit':1}},'query_groups',group_result,'result')
                                self.assertEqual(got.structured_content['result'],group_result)
                                got=await roundtrip('query_scene',{'request':{'action':'group_members','params':{'group_id':'school'},'limit':1}},'query_groups',{'total':1,'items':[{'id':'a'}],'next_offset':None},'result')
                                self.assertEqual(got.structured_content['result']['items'],[{'id':'a'}])
                                got=await roundtrip('execute_scripts',{'request':{'action':'group_edit','params':{'action':'rename','group_id':'school','name':'새 이름'}}},'group_edit',{'group_id':'school','group_count':1,'updated_count':0},'result')
                                self.assertFalse(got.is_error)
                                invalid=await session.call_tool('execute_scripts',{'request':{'action':'group_edit','params':{'action':'assign','object_ids':['a','a'],'group_id':'school'}}})
                                self.assertEqual(invalid.structured_content['error']['code'],'invalid_request')
                                legacy=asyncio.create_task(session.call_tool('get_scene',{}))
                                req=json.loads(await asyncio.wait_for(device.recv(),5))
                                await device.send(json.dumps({'id':req['id'],'ok':False,'error':'scene_response_too_large'}))
                                legacy_result=await legacy
                                self.assertIn('query_scene',str(legacy_result.content))
                                v136={**v135,'app_version':'0.13.6-dev','origin_pivot_version':1}
                                current=await roundtrip('get_capabilities',{},'script_capabilities',v136,'result')
                                self.assertIn('origin',current.structured_content['result']['scene_query']['actions'])
                                self.assertIn('reset_origin',current.structured_content['result']['android']['execute_scripts']['origin_pivot']['operations'])
                                origin={'object_id':'a','point':[1.0,2.0,3.0]}
                                got=await roundtrip('query_scene',{'request':{'action':'origin','params':{'object_id':'a'}}},'query_origin',origin,'result')
                                self.assertEqual(got.structured_content['result'],origin)
                                v17 = {**v136, "app_version": "0.17.0-dev", "scene_detail_version": 1}
                                current = await roundtrip("get_capabilities", {}, "script_capabilities", v17, "result")
                                self.assertIn("mesh_detail", current.structured_content["result"]["scene_query"]["actions"])
                                self.assertIn("saved", current.structured_content["result"]["android"]["capture_viewport"]["views"])
                                detail = {"object_id": "a", "total": 1, "faces": [], "next_offset": None, "texture": None}
                                got = await roundtrip("query_scene", {"request": {"action": "mesh_detail", "params": {"object_id": "a"}}},
                                                      "mesh_detail", detail, "result")
                                self.assertEqual(got.structured_content["result"], detail)
                                edit = {"action": "extrude_face", "object_id": "a", "face_index": 0, "distance": 1}
                                got = await roundtrip("execute_scripts", {"request": {"action": "mesh_edit", "params": edit}},
                                                      "mesh_edit", {"object_id": "a", "face_index": 0}, "result")
                                self.assertFalse(got.is_error)
                                studio = {"lighting": {}, "camera": None}
                                got = await roundtrip("query_scene", {"request": {"action": "studio"}}, "studio", studio, "result")
                                self.assertEqual(got.structured_content["result"], studio)
                                vertex = {"object_id": "a", "vertex_index": 0}
                                data = {**vertex, "position": [0, 0, 0], "vertex_count": 3}
                                got = await roundtrip("query_scene", {"request": {"action": "vertex", "params": vertex}},
                                                      "query_vertex", data, "result")
                                self.assertEqual(got.structured_content["result"], data)
                                moved = {**vertex, "position": [1, 0, 0]}
                                got = await roundtrip("execute_scripts", {"request": {"action": "move_vertex", "params": moved}},
                                                      "move_vertex", {**moved, "vertex_count": 3}, "result")
                                self.assertEqual(got.structured_content["result"]["position"], [1, 0, 0])
                                pivot={'mode':'custom','point':[1.0,2.0,3.0]}
                                got=await roundtrip('execute_scripts',{'request':{'action':'transform_edit','params':{'action':'set_pivot',**pivot}}},'transform_edit',{'updated_count':0,'pivot':pivot},'result')
                                self.assertFalse(got.is_error)
                                got=await roundtrip('execute_scripts',{'request':{'action':'transform_edit','params':{'action':'reset_origin','object_id':'a','mode':'bottom','point':None}}},'transform_edit',{'updated_count':1,'pivot':pivot},'result')
                                self.assertFalse(got.is_error)
                                got=await roundtrip('execute_scripts',{'request':{'action':'transform_edit','params':{'action':'transform','object_ids':['a'],'mode':'rotate','axis':2,'amount':90,'active_id':'a'}}},'transform_edit',{'updated_count':1,'pivot':pivot},'result')
                                self.assertFalse(got.is_error)
                                invalid=await session.call_tool('execute_scripts',{'request':{'action':'transform_edit','params':{'action':'transform','object_ids':['a','a'],'mode':'rotate','axis':2,'amount':90,'active_id':None}}})
                                self.assertEqual(invalid.structured_content['error']['code'],'invalid_request')
                                for code,unit,current,maximum in [('code_too_large','bytes',1025,1024),('batch_limit','scripts',2,1),('target_limit','objects',2,1)]:
                                    task=asyncio.create_task(session.call_tool('execute_scripts',{'request':{'params':{'code':'1;'}}}))
                                    req=json.loads(await asyncio.wait_for(device.recv(),5))
                                    detail={'stage':'request','current':current,'maximum':maximum,'unit':unit}
                                    await device.send(json.dumps({'id':req['id'],'ok':False,'error':{'code':code,'details':detail}}))
                                    error=(await task).structured_content['error']
                                    self.assertEqual(error['code'],code); self.assertEqual(error['details'],detail)
                                old_capture = asyncio.create_task(session.call_tool('capture_viewport', {}))
                                old_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                await device.send(json.dumps({'id':old_request['id'], 'ok':False, 'error':'invalid_command'}))
                                old_result = await asyncio.wait_for(old_capture, 5)
                                self.assertTrue(old_result.is_error)
                                self.assertEqual(old_result.structured_content['error']['code'], 'unsupported')
                                removed = await session.call_tool('capture_viewport', {'request': {'action': 'test_image', 'params': {}}})
                                self.assertTrue(removed.is_error)
                                self.assertEqual(removed.structured_content['error']['code'], 'unsupported')
                                for field in ('cursor', 'operation_id', 'expected_revision'):
                                    res = await session.call_tool('query_scene', {'request': {field: 'abc'}})
                                    self.assertTrue(res.is_error)
                                    self.assertEqual(res.structured_content['error']['code'], 'unsupported')
                                for req in ({'action': 'list', 'limit': 0}, {'action': 'list', 'params': {'unknown': True}}, {'bogus': True}):
                                    res = await session.call_tool('query_scene', {'request': req})
                                    self.assertTrue(res.is_error)
                                    self.assertEqual(res.structured_content['error']['code'], 'invalid_request')
                                lost_task = asyncio.create_task(session.call_tool('execute_scripts', {'request': {'params': {'code':'1;'}, 'operation_id':'job-disconnected-1'}}))
                                lost_request = json.loads(await asyncio.wait_for(device.recv(), 5))
                                self.assertEqual(lost_request['command'], 'execute_scripts')
                                await device.close()
                                lost = await asyncio.wait_for(lost_task, 5)
                                self.assertTrue(lost.is_error)
                                self.assertEqual(lost.structured_content['error']['outcome'], 'unknown')
                                self.assertEqual(lost.structured_content['error']['operation_id'], 'job-disconnected-1')
                                lost_job = await session.call_tool('manage_job', {'request': {'params': {'operation_id':'job-disconnected-1','device_id':device_id}}})
                                self.assertEqual(lost_job.structured_content['result']['status'], 'unknown')
                                self.assertEqual(lost_job.structured_content['result']['outcome'], 'unknown')
                                no_retry = await session.call_tool('execute_scripts', {'request': {'params': {'code':'1;'}, 'operation_id':'job-disconnected-1'}})
                                self.assertEqual(no_retry.structured_content['error']['code'], 'device_disconnected_outcome_unknown')
                                admin('revoke', json.loads(admin('list'))[0]['id'])
                                await asyncio.wait_for(device.wait_closed(), 6)
                                offline = await session.call_tool('query_scene', {})
                                self.assertTrue(offline.is_error)
                                self.assertEqual(offline.structured_content['error']['code'], 'device_offline')
                    with self.assertRaises(InvalidStatus):
                        async with websockets.connect('ws://127.0.0.1:18777/ws', additional_headers={'Authorization':'Bearer '+token}): pass
                    statuses = [(await http.post('http://127.0.0.1:18777/pair', json={'code':'INVALID'})).status_code for _ in range(11)]
                    self.assertIn(429, statuses)
            finally:
                proc.terminate()
                try: proc.wait(timeout=5)
                except subprocess.TimeoutExpired: proc.kill(); proc.wait()

if __name__ == '__main__': unittest.main()
