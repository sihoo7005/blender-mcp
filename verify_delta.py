"""Check the static VPN route with the same metadata and hashes as the client."""
import sys, json, tempfile, urllib.request, re
from pathlib import Path
from prepare_release import sha,require
import apk_delta

def check(base,target):
    root='http://127.0.0.1:8787/blender-updates/'
    key=sha(base)
    with urllib.request.urlopen(root+key+'.json',timeout=10) as response:
        meta=json.load(response)
    require(meta['base_sha256']==key and meta['target_sha256']==sha(target),'Wrong release')
    require(re.fullmatch(r'blender-[0-9.]+-to-[0-9.]+[.]patch',meta['patch']),'Invalid name')
    with tempfile.TemporaryDirectory() as td:
        patch=Path(td)/'delta'
        result=Path(td)/'result.apk'
        with urllib.request.urlopen(root+meta['patch'],timeout=15) as response:
            patch.write_bytes(response.read(128*1024*1024+1))
        require(patch.stat().st_size==meta['size'] and sha(patch)==meta['patch_sha256'],'Invalid download')
        apk_delta.apply(base,patch,result)
        require(sha(result)==sha(target),'Mismatch')
        print('Verified download',meta['version'],meta['size'])

if __name__=='__main__': check(Path(sys.argv[1]),Path(sys.argv[2]))
