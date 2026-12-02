#!/usr/bin/env python3
import argparse,json,os,urllib.request,uuid
from pathlib import Path
p=argparse.ArgumentParser(description='Transcribe a 16 kHz mono PCM16 WAV with a BabbleScribe-compatible server')
p.add_argument('wav',type=Path)
p.add_argument('--url',default='http://127.0.0.1:8787')
p.add_argument('--model',default='whisper-large-v3')
p.add_argument('--language',default='auto')
a=p.parse_args()
token=os.environ.get('BABBLESCRIBE_TOKEN') or os.environ.get('BABBLEFLOW_TOKEN') or os.environ.get('MURMUR_TOKEN')  # brand-legacy
if not token: p.error('Set BABBLESCRIBE_TOKEN in the environment')
boundary=uuid.uuid4().hex
fields=[]
for key,value in [('model',a.model),('language',a.language)]:
    fields.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
fields.append(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="audio.wav"\r\nContent-Type: audio/wav\r\n\r\n'.encode()+a.wav.read_bytes()+f'\r\n--{boundary}--\r\n'.encode())
request=urllib.request.Request(a.url.rstrip('/')+'/v1/audio/transcriptions',data=b''.join(fields),headers={'Authorization':'Bearer '+token,'Content-Type':'multipart/form-data; boundary='+boundary})
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs): return None
with urllib.request.build_opener(NoRedirect).open(request,timeout=190) as response:
    print(json.dumps(json.load(response),ensure_ascii=False,indent=2))
