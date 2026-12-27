"""Publish already-built Blender updates. No build or relay deployment."""
from prepare_release import APK, ROOT, TOOLS, CERT, require, sha, run
from pathlib import Path
import os, re, tempfile, json, shutil, argparse
import apk_delta

SDK=TOOLS/'sdk/build-tools/34.0.0'
WEB=ROOT.parent/'dashboard/dist/blender-updates'
FILES=ROOT.parent/'files'
def inspect(path):
    sig=run([SDK/'apksigner','verify','--print-certs',path],dict(os.environ,JAVA_HOME=str(TOOLS/'jdk')))
    require(f'certificate SHA-256 digest: {CERT}' in sig,'Wrong signer')
    line=run([SDK/'aapt','dump','badging',path]).splitlines()[0]
    match=re.match(r"package: name='com[.]sihoo[.]blendermcp' versionCode='(\d+)' versionName='(\d+[.]\d+[.]\d+)(?:-dev)?'",line)
    require(match,'Wrong package or version')
    return int(match[1]),match[2]

def publish(target,bases):
    code,version=inspect(target)
    digest=sha(target)
    archive=FILES/f'blender-mcp-v{version}-debug.apk'
    if archive.exists():
        require(sha(archive)==digest,'Existing release differs. Increment the version.')
    else:
        with tempfile.NamedTemporaryFile(dir=FILES) as f:
            with target.open('rb') as src: shutil.copyfileobj(src,f)
            f.flush()
            require(sha(Path(f.name))==digest,'Build changed')
            os.link(f.name,archive)
    WEB.mkdir(mode=0o700,exist_ok=True)
    for base in bases:
        old,previous=inspect(base)
        require(old<code and previous!=version,'Expected an older base')
        key=sha(base)
        name=f'blender-{previous}-to-{version}.patch'
        with tempfile.TemporaryDirectory(dir=TOOLS) as td:
            patch=Path(td)/name
            restored=Path(td)/'restored.apk'
            apk_delta.create(base,archive,patch)
            apk_delta.apply(base,patch,restored)
            require(sha(restored)==digest,'Failed round trip')
            meta=dict(version=version,version_code=code,base_sha256=key,target_sha256=digest,
                      patch=name,patch_sha256=sha(patch),size=patch.stat().st_size)
            dest=WEB/(key+'.json')
            if dest.exists():
                prev=json.loads(dest.read_text())
                require(prev['version_code']<=code,'Newer patch already published')
            if (WEB/name).exists():
                require(sha(WEB/name)==meta['patch_sha256'],'Patch name conflict')
            else:
                patch.chmod(0o600)
                os.replace(patch,WEB/name)
            tmp=Path(td)/'metadata'
            tmp.write_text(json.dumps(meta))
            tmp.chmod(0o600)
            os.replace(tmp,dest)
            print(previous,'->',version,meta['size'],'bytes')

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('bases',type=Path,nargs='+')
    p.add_argument('--target',type=Path,default=APK)
    args=p.parse_args()
    publish(args.target.resolve(),[b.resolve() for b in args.bases])
