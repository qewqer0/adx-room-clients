"""Use Git dependency commits in the upstream packages-lock.json without following moving branches."""
import concurrent.futures
import hashlib
import json
from pathlib import Path,PurePosixPath
import os
import tarfile
import urllib.request
import http.client
import time
from originals import HTTPSOnly, SourceError, sha

PACKAGES={
    "com.annulusgames.lit-motion":("annulusgames/LitMotion","ab6e92bfe78ff911def2fd3c4e9c79bb5a186946","src/LitMotion/Assets/LitMotion"),
    "com.coplaydev.unity-mcp":("CoplayDev/unity-mcp","81542a7e86292b5c4c21b1782c5af23b567f45ce","MCPForUnity"),
    "com.gilzoide.sqlite-net":("gilzoide/unity-sqlite-net","08248bd5884d8eb932a837aa56d4ff456daf913f",""),
    "com.github-glitchenzo.nugetforunity":("GlitchEnzo/NuGetForUnity","9b5989b98f668c7ef409b3c5a1d5192612703eb5","src/NuGetForUnity"),
    "unity-missing-scripts-finder":("RimuruDev/Unity-MissingScriptsFinder","b8b0b773b7e189d8e955f276fd0ade36cd4a879d","")
}
DIGESTS={
    "com.annulusgames.lit-motion":"f111c033e872b5d1ee28da6dbcc2c435636cd23a02c15c90f2fa36027cd5d3e2",
    "com.coplaydev.unity-mcp":"dfb910656debbea8dddacd05bf849de266c4d5a9f7f99e8c71250f83d022fede",
    "com.gilzoide.sqlite-net":"61434a1c2cee36910a16b2bb9986f1f8edaf4df4a771bc15f132bbc908bb185b",
    "com.github-glitchenzo.nugetforunity":"9f1a80146a6e0291cd2c333324a9cad5ea353ae5d98d9934cf8e9691bdbb7fda",
    "unity-missing-scripts-finder":"f93adc8e8260d918ac61b4aec34a83d70b0bc3ebe69c9f386640cb680f33c184"
}
def inspect(path,key,dest=None):
    _,_,folder=PACKAGES[key]
    hashes={}
    size=0
    info={}
    with tarfile.open(path,mode="r|gz") as tf:
        for m in tf:
            if not m.isfile() or '/' not in m.name:continue
            name=m.name.split('/',1)[1]
            if folder and not name.startswith(folder+'/'):continue
            if folder:name=name[len(folder)+1:]
            rel=PurePosixPath(name)
            if name in hashes or rel.is_absolute() or ".." in rel.parts or "\\" in name or ":" in name or ".git" in rel.parts:
                raise SourceError("Unity 包路径不符合预期。")
            size+=m.size
            if size>420*1024**2:raise SourceError("Unity 包大小异常。")
            with tf.extractfile(m) as f:b=f.read()
            if name=='package.json':info=json.loads(b.decode('utf-8-sig'))
            hashes[name]=hashlib.sha256(b).hexdigest()
            if dest:
                p=dest/name
                if not p.resolve().is_relative_to(dest.resolve()):raise SourceError("Unity 包越界。")
                p.parent.mkdir(parents=True,exist_ok=True)
                with p.open('xb') as w:w.write(b)
    if info.get("name")!=key:raise SourceError("未找到对应的 Unity 依赖："+key)
    digest=hashlib.sha256(json.dumps(hashes,sort_keys=True,separators=(',',':')).encode()).hexdigest()
    if DIGESTS.get(key)!=digest:
        raise SourceError("Unity 固定依赖校验不符："+key+" "+digest+" ("+str(info['version'])+")")
    return digest

def pkgfile(cache,key):
    return Path(cache)/(key+'-'+PACKAGES[key][1]+'.tar.gz')

def fetch(cache,key,stopped):
    repo,rev,folder=PACKAGES[key]
    out=pkgfile(cache,key)
    if out.is_file():
        inspect(out,key)
        return
    for url in (f"https://codeload.github.com/{repo}/tar.gz/{rev}",f"https://api.github.com/repos/{repo}/tarball/{rev}"):
        try:
            req=urllib.request.Request(url,headers={"User-Agent":"ADX-Room-Start/2.0"})
            with urllib.request.build_opener(HTTPSOnly()).open(req,timeout=40) as response:
                if response.status!=200:continue
                with out.with_suffix('.part').open("wb") as f:
                    while True:
                        if stopped():raise SourceError("已停止。")
                        block=response.read(262144)
                        if not block:break
                        f.write(block)
                        if f.tell()>256*1024**2:raise SourceError("Unity 依赖下载大小异常。")
            out.with_suffix('.part').replace(out)
            inspect(out,key)
            return
        except (OSError,EOFError,tarfile.TarError,http.client.HTTPException):continue
    raise SourceError("获取 Unity 依赖失败，重试将复用已下载的包："+key)

def get_packages(cache,notify,stopped):
    cache=Path(cache)
    cache.mkdir(exist_ok=True,parents=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        jobs=[pool.submit(fetch,cache,key,stopped) for key in PACKAGES]
        for i,job in enumerate(concurrent.futures.as_completed(jobs),1):
            job.result()
            notify(i)

def apply(project,cache):
    path=project/'Packages/manifest.json'
    data=json.loads(path.read_text("utf8"))
    lockfile=project/'Packages/packages-lock.json'
    lockdata=json.loads(lockfile.read_text("utf8"))
    lock=lockdata["dependencies"]
    # This isolated project builds only Android ARM64. The Linux desktop SDKs
    # and the Linux cross-compilers otherwise add three unrelated large downloads.
    desktop={"com.unity.toolchain.linux-x86_64-linux","com.unity.toolchain.win-x86_64-linux",
             "com.unity.sdk.linux-x86_64","com.unity.sysroot.base"}
    if any(desktop.intersection(info.get("dependencies",{})) for key,info in lock.items() if key not in desktop):
        raise SourceError("有其他依赖需要 Linux 构建工具，版本与开局包不一致。")
    for key in desktop:
        data["dependencies"].pop(key,None)
        lock.pop(key,None)
    lockfile.write_text(json.dumps(lockdata,indent=2),"utf8")
    for key,(repo,rev,_) in PACKAGES.items():
        if lock[key]['hash']!=rev:raise SourceError("Unity 依赖锁定版本不匹配："+key)
        target=project/'ThirdParty'/key
        target.mkdir(exist_ok=False)
        inspect(pkgfile(cache,key),key,target)
        data["dependencies"][key]="file:../ThirdParty/"+key
    path.write_text(json.dumps(data,indent=2),"utf8")
    print("Verified 5 pinned Unity Git dependencies",flush=True)
