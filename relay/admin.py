"""Local operator tool. Only `issue` prints a one-time pairing code."""
import argparse
import json
import os
from pathlib import Path
from state import State

parser = argparse.ArgumentParser()
parser.add_argument('action', choices=['issue', 'status', 'list', 'revoke'])
parser.add_argument('device_id', nargs='?')
parser.add_argument('--name')
args = parser.parse_args()
state = State(os.environ.get('BLENDER_MCP_STATE_DIR', str(Path.home() / '.local/share/blender-mcp')))
if args.action == 'issue':
    if args.device_id: parser.error('issue does not take a device ID')
    print(state.issue(args.name))
elif args.action == 'status':
    print('registered' if state.exists() else 'not registered')
elif args.action == 'list':
    print(json.dumps(state.devices(), ensure_ascii=False))
else:
    if not args.device_id: parser.error('revoke requires a device ID')
    if not state.revoke(args.device_id): parser.error('device not found')
    print('revoked')
