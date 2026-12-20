"""Pinned upstream inputs for the two Android builds. No account or token is needed."""
from __future__ import annotations

import concurrent.futures
import hashlib
import http.client
import os
import re
import shutil
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit

RELEASES = {
    "adx": ("2394425147/astrodx", "v2.2.0.0023", "2.2.0.0023.apk", "468843755",
            88774024, "314447d1196fc661b295bca428259239241782776db6e44668c3e6d3f036a6e9"),
    "mingit": ("git-for-windows/git", "v2.56.1.windows.2", "MinGit-2.56.1.2-64-bit.zip", "813861615",
               52686313,"e9a9cad9be796c049d2bf709aadb728d85615011675b8e0c67548bda66f30d28"),
}
MAJ_REPOS = [
    ("", "MajdataPlay", "f854bc47c71bac056c53cbed23f1f7785badac0e"),
    ("Assets/Plugins/HidSharp", "HidSharp", "e80148d3ef0c04fcc3616f680940e8f56f47abc6"),
    ("Assets/Plugins/MajRadar", "MajRadar", "81c5b843aea3c078bf3bd8b0cddf9a43ac45e040"),
    ("Assets/Plugins/ManagedBass", "ManagedBass", "8d008707f7d193e0b5d3ade66bc12039ef869005"),
    ("ThirdParty/FFmpeg.AutoGen", "FFmpeg.AutoGen", "51afb07b99dfb2ffea5b8ff2112f7e3434cb7e74"),
    ("ThirdParty/UniTask", "UniTask", "17d484ccfd1d549dbeb283d49348f83bbe9092fe"),
]
MAJ_ZIP_SHA = "3816d80df5bbdeb5a777939e0d4627ee90f67b64fc9bf007310b8980d3031d45"
CHUNK = 4*1024*1024

class SourceError(Exception):
    pass

def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream,"sha256").hexdigest()

def trusted(url):
    parts = urlsplit(url)
    host = parts.hostname or ""
    if parts.scheme!="https" or parts.username or parts.password or parts.port not in (None,443) or not (
            host in {"github.com","api.github.com","codeload.github.com"} or host.endswith(".githubusercontent.com")):
        raise SourceError("官方资源跳转地址不符合预期，已停止。")
    return url

class HTTPSOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return super().redirect_request(req,fp,code,msg,headers,trusted(newurl))

def github_asset(which, folder, callback=lambda a,b:None, stopped=lambda:False):
    """Fetch from the official release, resume validated byte ranges and check the whole file."""
    repo,tag,filename,asset,total,checksum=RELEASES[which]
    cache=Path(folder)
    cache.mkdir(parents=True,exist_ok=True)
    out=cache/filename
    if out.is_file() and out.stat().st_size==total and sha(out)==checksum:
        callback(total,total)
        return out
    partial=cache/(filename+".parts")
    partial.mkdir(exist_ok=True)
    if partial.resolve().parent!=cache.resolve():
        raise SourceError("下载缓存路径异常。")
    spans=[(i,min(i+CHUNK,total)) for i in range(0,total,CHUNK)]
    parts=[partial/("%04d.bin"%i) for i in range(len(spans))]
    counts=[p.stat().st_size if p.is_file() else 0 for p in parts]
    lock=threading.Lock()
    bad=threading.Event()
    last=[0.]
    def tick():
        with lock:
            if time.monotonic()-last[0]>.9 or sum(counts)==total:
                callback(sum(counts),total)
                last[0]=time.monotonic()
    def cancel():
        if stopped() or bad.is_set():
            raise SourceError("已停止。")
    def open_range(url,lo,hi):
        req=urllib.request.Request(trusted(url),headers={
            "User-Agent":"ADX-Room-Start/2.0","Accept":"application/octet-stream",
            "Range":f"bytes={lo}-{hi-1}", "Accept-Encoding":"identity"})
        return urllib.request.build_opener(HTTPSOnly()).open(req,timeout=16)
    mirrors=[f"https://github.com/{repo}/releases/download/{tag}/{filename}",
             f"https://api.github.com/repos/{repo}/releases/assets/{asset}"]
    exceptions=(OSError,http.client.HTTPException,ValueError)
    # Resolve once to avoid a request per range to the public release API.
    def resolve():
        for mirror in mirrors:
            cancel()
            try:
                with open_range(mirror,0,1) as response:
                    if response.status==206 and response.headers.get("Content-Range")==f"bytes 0-0/{total}":
                        return trusted(response.geturl())
                    if response.status==200 and response.headers.get("Content-Length")==str(total):
                        tmp=cache/(filename+".partial")
                        with tmp.open("wb") as target:
                            while True:
                                cancel()
                                buff=response.read(65536)
                                if not buff:break
                                target.write(buff)
                                if target.tell()>total:raise SourceError("原版文件长度异常。")
                                callback(target.tell(),total)
                        if tmp.stat().st_size==total and sha(tmp)==checksum:
                            tmp.replace(out)
                            return None
            except exceptions:continue
        raise SourceError(f"官方站点暂时不可用，重试会保留进度。也可按说明导入 {filename}。")
    for i,(lo,hi) in enumerate(spans):
        if counts[i]>hi-lo or parts[i].is_symlink():
            raise SourceError(f"缓存异常，请移出 run/cache/{filename}.parts 后重试。")
    tick()
    target=[resolve()] if sum(counts)<total else [""]
    if target[0] is None:return out
    def download(i):
        start,end=spans[i]
        limit=time.monotonic()+3*3600
        fails=0
        while counts[i]<end-start:
            cancel()
            before=counts[i]; lo=start+before
            if time.monotonic()>limit:
                raise SourceError(f"{filename} 网络过慢，请稍后重试，可继续断点下载。")
            link=target[0]
            try:
                with open_range(link,lo,end) as response:
                    if response.status!=206 or response.headers.get("Content-Range")!=f"bytes {lo}-{end-1}/{total}":
                        raise SourceError("网络未正确返回分段数据，请更换网络或使用本地原版。")
                    with parts[i].open("ab") as f:
                        while counts[i] < end-start:
                            cancel()
                            bs=response.read(min(32768,end-start-counts[i]))
                            if not bs:break
                            f.write(bs)
                            counts[i]+=len(bs)
                            tick()
            except exceptions as e:
                if isinstance(e,urllib.error.HTTPError) and e.code in (401,403,410):
                    with lock:
                        if target[0]==link:
                            target[0]=resolve()
                            if not target[0]:raise SourceError("资源地址已更新，请重新开始。")
            if counts[i] <= before:
                fails+=1
                if fails>=4:raise SourceError(f"{filename} 下载中断，重试会续传。可用本地原版。")
                time.sleep(fails)
            else:fails=0
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        jobs=[pool.submit(download,i) for i in range(len(spans))]
        try:
            for job in concurrent.futures.as_completed(jobs):job.result()
        except Exception:
            bad.set()
            for job in jobs:job.cancel()
            raise
    tmp=cache/(filename+".partial")
    with tmp.open("wb") as fh:
        for piece in parts:
            cancel()
            with piece.open("rb") as inp:shutil.copyfileobj(inp,fh,1048576)
    if tmp.stat().st_size!=total or sha(tmp)!=checksum:
        raise SourceError(f"{filename} 的 SHA-256 与官方值不同，已停止。请移出 run/cache/{filename}.parts 后重试。")
    tmp.replace(out)
    for piece in parts:
        try:piece.unlink()
        except OSError:pass
    callback(total,total)
    return out
