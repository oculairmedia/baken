"""Create a synthetic agent/conversation in an isolated owned App Server.

Run inside its network namespace. The capability token is read locally and
never printed. The generated scope contains identifiers only.
"""
import asyncio
import json
import re
import sys
from pathlib import Path

import aiohttp


async def main(root):
    log = (root / 'wrapper.log').read_text()
    matches = re.findall(r'Owned App Server ready at (ws://127\.0\.0\.1:\d+)', log)
    if not matches:
        raise RuntimeError('isolated App Server is not ready')
    token = (root / 'backend/ws-token').read_text().strip()
    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(matches[-1], headers={'Authorization': 'Bearer ' + token}) as ws:
            await ws.send_json(dict(type='runtime_start', request_id='voice-proof-create',
                                    create_agent={'body': {'name': 'voice-proof-synthetic',
                                                           'model': 'ollama/bench-model'}},
                                    create_conversation={'body': {}}, mode='unrestricted'))
            async with asyncio.timeout(30):
                async for message in ws:
                    data = json.loads(message.data)
                    if data.get('request_id') == 'voice-proof-create' and data.get('type') == 'runtime_start_response':
                        if not data.get('success') or not data.get('runtime'):
                            raise RuntimeError('synthetic runtime creation refused: ' + str(data.get('error')))
                        runtime = data['runtime']
                        (root / 'scope.json').write_text(json.dumps(runtime))
                        await ws.send_json(dict(type='input', request_id='voice-proof-seed', runtime=runtime,
                                                payload={'kind': 'create_message', 'messages': [
                                                    {'role': 'user', 'client_message_id': 'voice-proof-seed-1', 'content':
                                                     'For our travel plan choose the second option:\n'
                                                     '1. Linux\n2. Windows'}]}))
                        async with asyncio.timeout(15):
                            async for response in ws:
                                event = json.loads(response.data)
                                if event.get('request_id') == 'voice-proof-seed':
                                    print('seed response:', event.get('type'),
                                          'accepted=', event.get('accepted'), 'error=', event.get('error'))
                                    if event.get('accepted') is not True:
                                        raise RuntimeError('seed input was not accepted')
                                    break
                        await asyncio.sleep(2)
                        await ws.send_json(dict(type='conversation_messages_list', request_id='voice-proof-read',
                                                conversation_id=runtime['conversation_id'],
                                                query={'agent_id': runtime['agent_id'], 'limit': 8, 'order': 'desc'}))
                        async with asyncio.timeout(15):
                            async for response in ws:
                                event = json.loads(response.data)
                                if event.get('request_id') == 'voice-proof-read':
                                    rows = event.get('messages') or []
                                    print('readback success=', event.get('success'), 'message count=', len(rows),
                                          'seed present=', any('For our travel plan' in json.dumps(row) for row in rows))
                                    if not any('For our travel plan' in json.dumps(row) for row in rows):
                                        raise RuntimeError('seed not visible in selected conversation')
                                    break
                        return
            raise RuntimeError('synthetic runtime closed without a response')


if __name__ == '__main__':
    asyncio.run(main(Path(sys.argv[1]).resolve()))
