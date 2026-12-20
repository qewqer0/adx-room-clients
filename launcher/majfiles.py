"""Download the official MajdataPlay trees. Accept only the exact build inputs."""
from __future__ import annotations
import gzip
import hashlib
import http.client
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import tarfile
import time
import urllib.request
import zipfile

from originals import MAJ_REPOS, MAJ_ZIP_SHA, HTTPSOnly, SourceError, sha

MANIFEST="719e25f4cf29622abbdd844923cc5aac804fd02d2f0e003b40d1845b9f7f097f"

def manifest():
    raw=gzip.decompress((Path(__file__).resolve().parent/"guide/maj-files.json.gz").read_bytes())
    if hashlib.sha256(raw).hexdigest()!=MANIFEST:raise SourceError("Maj 文件清单已改变，请重新解压开局包。")
    data=json.loads(raw)
    if len(data)!=11698:raise SourceError("Maj 文件清单不完整。")
    return data

def group(all_files,index):
    if index:
        prefix=MAJ_REPOS[index][0]+"/"
        return {n[len(prefix):]:spec for n,spec in all_files.items() if n.startswith(prefix)}
    return {n:spec for n,spec in all_files.items() if not any(n.startswith(sub+"/") for sub,_,_ in MAJ_REPOS[1:])}

def apply_stream(name,spec,stream,destination):
    size,want=spec
    digest=hashlib.sha256()
    file=None
    if destination is not None:
        rel=PurePosixPath(name)
        if rel.is_absolute() or ".." in rel.parts or "\\" in name or ":" in name:
            raise SourceError("Maj 源码中存在不支持的路径。")
        path=destination/name
        if not path.resolve().is_relative_to(destination.resolve()):raise SourceError("Maj 路径超出独立目录。")
        path.parent.mkdir(parents=True,exist_ok=True)
        file=path.open("xb")
    try:
        while size:
            buf=stream.read(min(1024*1024,size))
            if not buf:raise SourceError("上游文件不完整："+name)
            digest.update(buf)
            if file:file.write(buf)
            size-=len(buf)
        if digest.hexdigest()!=want or stream.read(1):raise SourceError("Maj 文件版本不匹配："+name)
    finally:
        if file:file.close()

def extract_tree(archive,index,all_files,dest=None):
    prefix,repo,rev=MAJ_REPOS[index]
    todo=group(all_files,index)
    with tarfile.open(archive,mode="r|gz") as tf:
        for m in tf:
            if not m.isfile():continue
            if "/" not in m.name:continue
            name=m.name.split("/",1)[1]
            if name not in todo:continue
            spec=todo.pop(name)
            if m.size!=spec[0]:raise SourceError("Maj 源码文件大小不匹配："+name)
            with tf.extractfile(m) as f:apply_stream(name,spec,f,dest/prefix if dest else None)
    if todo:raise SourceError(f"{repo} 压缩包缺少构建文件 {next(iter(todo))}。")

def archive_name(index):
    prefix,repo,rev=MAJ_REPOS[index]
    return repo+"-"+rev+".tar.gz"

def download(index,root,all_files,notify,stopped):
    prefix,repo,rev=MAJ_REPOS[index]
    wanted=root/archive_name(index)
    if wanted.is_file():
        marker=wanted.with_suffix(".sha256")
        if marker.is_file() and marker.read_text("utf8").strip()==sha(wanted):return wanted
        try:
            extract_tree(wanted,index,all_files)
            marker.write_text(sha(wanted),"utf8")
            return wanted
        except (OSError,tarfile.TarError,SourceError,EOFError):pass
    part=wanted.with_suffix(".part")
    urls=(f"https://codeload.github.com/TeamMajdata/{repo}/tar.gz/{rev}",
          f"https://api.github.com/repos/TeamMajdata/{repo}/tarball/{rev}")
    for url in urls:
        try:
            req=urllib.request.Request(url,headers={"User-Agent":"ADX-Room-Start/2.0","Accept-Encoding":"identity"})
            opener=urllib.request.build_opener(HTTPSOnly())
            with opener.open(req,timeout=65) as response:
                if response.status!=200:continue
                with part.open("wb") as out:
                    ts=0
                    while True:
                        if stopped():raise SourceError("已停止。")
                        chunk=response.read(262144)
                        if not chunk:break
                        out.write(chunk)
                        if out.tell()>1500*1024*1024:raise SourceError("Maj 原版归档体积异常。")
                        if time.monotonic()-ts>1:
                            ts=time.monotonic()
                            notify(index,repo,out.tell())
            notify(index,repo,-1)
            extract_tree(part,index,all_files)
            part.replace(wanted)
            wanted.with_suffix(".sha256").write_text(sha(wanted),"utf8")
            return wanted
        except (OSError,EOFError,tarfile.TarError,http.client.HTTPException):continue
    raise SourceError(f"无法完整获取 {repo}，之前通过校验的源码会保留。可将配套的 Maj-source.zip 放入 input。")

def get_trees(root,notify,stopped):
    root=Path(root)
    root.mkdir(parents=True,exist_ok=True)
    expected=manifest()
    for i,(_,repo,_) in enumerate(MAJ_REPOS):
        if stopped():raise SourceError("已停止。")
        notify(i,repo,0)
        download(i,root,expected,notify,stopped)
    return root

def export_verified(source,project):
    """Use this only in the temporary skill copy. Never extract unknown archive paths."""
    files=manifest()
    project.mkdir(parents=True,exist_ok=False)
    if source.is_file():
        if sha(source)!=MAJ_ZIP_SHA:raise SourceError("Maj-source.zip SHA-256 与配套版本不一致。")
        with zipfile.ZipFile(source) as z:
            if len(z.namelist())!=len(files):raise SourceError("Maj 备用包文件数量异常。")
            for name,spec in files.items():
                with z.open(name) as src:apply_stream(name,spec,src,project)
    else:
        for i in range(len(MAJ_REPOS)):
            extract_tree(source/archive_name(i),i,files,project)
    print("Verified Maj upstream files",len(files),flush=True)

if __name__=="__main__":
    import sys
    prev=[-5]
    def display(i,repo,n):
        v=n//1048576
        if n<=0 or v>=prev[0]+20:
            print(i, repo, v,flush=True)
            prev[0]=v
    get_trees(sys.argv[1],display,lambda:False)
    print("All 6 upstream source trees verified",flush=True)
